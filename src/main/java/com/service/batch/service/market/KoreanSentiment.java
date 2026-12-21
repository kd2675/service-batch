package com.service.batch.service.market;

import com.service.batch.service.market.FearGreedReport.Origin;
import com.service.batch.service.market.FearGreedReport.Point;
import com.service.batch.service.market.FearGreedReport.Series;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.parser.Parser;
import org.springframework.web.client.RestClientResponseException;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static com.service.batch.service.market.FearGreedReport.append;
import static com.service.batch.service.market.MarketIndex.KR_SENTIMENT;

/** The feeds measure different things. Choose an entire series, never splice their days together. */
@Slf4j
final class KoreanSentiment {
    // Leave time for both 1.8 s HTTP requests inside IndexReport's 3 s budget.
    private static final int BACKUP_DELAY_MS = 750;
    private static final int FEED_TIMEOUT_MS = 2050;
    private static final Duration CHECK_INTERVAL = Duration.ofMinutes(15);
    private static final Duration MAX_ESTIMATE_AGE = Duration.ofHours(1);
    private static final LocalTime CHECK_CLOSE = LocalTime.of(15, 45);
    private static final Pattern GAUGE = Pattern.compile("([0-9]{1,3}(?:[.][0-9])?) / 100 — (.+)");
    private static final Pattern STAMP = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2}) · (장중 추정|종가 확정|종가 잠정|종가 검증 전) · (\\d{1,2})[.] (\\d{1,2})[.] (\\d{2}:\\d{2}) KST( · 갱신 지연 · 마지막 수신값)?");
    private static final Pattern ITEM = Pattern.compile(
            "(\\d{4})년 (\\d{1,2})월 (\\d{1,2})일 코스피 공포탐욕지수 ([0-9]{1,3}(?:[.][0-9])?) \\((.+)\\)");
    private final Clock clock;
    private final Feed primary = new Feed(Origin.APPNALY);
    private final Feed backup = new Feed(Origin.DAILY);

    KoreanSentiment(Clock clock) {
        this.clock = clock.withZone(KR_SENTIMENT.zone);
    }

    Series load(MarketClient client) {
        var request = primary.readAsync(() -> appnaly(client.fearGreed(KR_SENTIMENT)));
        // Time out only the copy. A slow primary can still win while the backup is in flight.
        var quick = request.copy().completeOnTimeout(null, BACKUP_DELAY_MS, TimeUnit.MILLISECONDS).join();
        if (isCurrent(quick)) return quick;

        var fallback = backup.readAsync(() -> daily(client.koreaFearGreedDaily()));
        var main = request.join();
        if (isCurrent(main)) return main;
        var alternative = fallback.join();
        if (main == null || expiredEstimate(main)) return alternative;
        if (alternative == null) return main;
        int order = alternative.latestDate().compareTo(main.latestDate());
        return order > 0 || (order == 0 && main.estimate() != null) ? alternative : main;
    }

    private boolean isCurrent(Series series) {
        if (series == null) return false;
        var now = LocalDateTime.now(clock);
        if (series.estimate() == null) return !series.latestDate().isBefore(expectedClose(now));
        return now.toLocalTime().isBefore(CHECK_CLOSE) && !expiredEstimate(series);
    }

    private boolean expiredEstimate(Series series) {
        return series.estimate() != null && (!series.latestDate().equals(LocalDate.now(clock))
                || series.estimate().isBefore(clock.instant().minus(MAX_ESTIMATE_AGE)));
    }

    // Weekdays are a freshness hint only. Holidays and delayed releases are possible.
    static LocalDate expectedClose(LocalDateTime now) {
        var date = now.toLocalTime().isBefore(CHECK_CLOSE) ? now.toLocalDate().minusDays(1) : now.toLocalDate();
        while (date.getDayOfWeek().getValue() > 5) date = date.minusDays(1);
        return date;
    }

    // One refresh per provider and worker, including failed attempts. No background polling.
    private final class Feed {
        private final Origin origin;
        private final ReentrantLock lock = new ReentrantLock();
        private Instant next = Instant.MIN;
        private Series cached;

        Feed(Origin origin) { this.origin = origin; }

        CompletableFuture<Series> readAsync(Supplier<Series> fetch) {
            return CompletableFuture.supplyAsync(() -> read(fetch), Thread::startVirtualThread)
                    .completeOnTimeout(null, FEED_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }

        private Series read(Supplier<Series> fetch) {
            lock.lock();
            try {
                if (clock.instant().isBefore(next)) return cached;
                next = clock.instant().plus(CHECK_INTERVAL);
                cached = null;
                var result = fetch.get();
                if (result.latestDate().isAfter(LocalDate.now(clock))) throw new MarketCache.MissingQuote();
                cached = result;
                return result;
            } catch (RestClientResponseException response) {
                var headers = response.getResponseHeaders();
                var retry = headers == null ? null : headers.getFirst("Retry-After");
                var deadline = retryAfter(retry, clock.instant());
                if (response.getStatusCode().value() == 429 && deadline == null) {
                    deadline = clock.instant().plus(Duration.ofHours(1));
                }
                if (deadline != null && deadline.isAfter(next)) next = deadline;
                log.warn("{} HTTP {} · next check after {}", origin, response.getStatusCode().value(), next);
                return null;
            } catch (RuntimeException invalid) {
                log.warn("{} unavailable ({})", origin, invalid.getClass().getSimpleName());
                return null;
            } finally {
                lock.unlock();
            }
        }
    }

    static Instant retryAfter(String value, Instant now) {
        if (value == null) return null;
        try {
            if (value.matches("[0-9]+")) return now.plusSeconds(Long.parseLong(value));
            return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeException | ArithmeticException | NumberFormatException invalid) {
            return null;
        }
    }

    private Series appnaly(byte[] html) {
        var doc = Jsoup.parse(new String(html, StandardCharsets.UTF_8));
        var title = doc.selectFirst("h1");
        var signal = doc.selectFirst("h2:matches(^코스피 · 심리 변화$) + p");
        var previous = doc.selectFirst("div:matchesOwn(^전 거래일$) + div");
        var table = doc.selectFirst("table:has(th:matchesOwn(^공포점수$))");
        if (title == null || !"코스피 공포탐욕지수".equals(title.text()) || signal == null || previous == null
                || table == null || !"날짜 공포점수 구간 전일 대비".equals(table.select("thead th").text())) {
            throw new MarketCache.MissingQuote();
        }
        var header = title.closest("section");
        if (header == null) throw new MarketCache.MissingQuote();
        var gauge = GAUGE.matcher(header.select("svg[aria-label*=/ 100]").attr("aria-label"));
        var stamp = STAMP.matcher(signal.text());
        if (!gauge.matches() || !stamp.matches()) throw new MarketCache.MissingQuote();
        double latest = Double.parseDouble(gauge.group(1));
        validateAppnalyRating(latest, gauge.group(2));
        var day = LocalDate.parse(stamp.group(1));
        if (!header.text().contains("기준일: " + day)) throw new MarketCache.MissingQuote();
        var mode = stamp.group(2);
        if (day.getMonthValue() != Integer.parseInt(stamp.group(3)) || day.getDayOfMonth() != Integer.parseInt(stamp.group(4))) {
            throw new MarketCache.MissingQuote();
        }
        var updated = day.atTime(LocalTime.parse(stamp.group(5))).atZone(clock.getZone()).toInstant();
        if (updated.isAfter(clock.instant())) throw new MarketCache.MissingQuote();
        Instant estimate = mode.equals("장중 추정") ? updated : null;

        var points = new ArrayList<Point>();
        append(points, new Point(day, latest));
        boolean first = true;
        for (var row : table.select("tbody tr")) {
            var cells = row.select("td");
            if (cells.size() != 4) throw new MarketCache.MissingQuote();
            var date = LocalDate.parse(cells.getFirst().ownText());
            double score = Double.parseDouble(cells.get(1).text());
            validateAppnalyRating(score, cells.get(2).text());
            boolean pending = cells.getFirst().selectFirst("small") != null;
            if (first && date.equals(day)) {
                if (estimate != null || score != points.getFirst().score() || !gauge.group(2).equals(cells.get(2).text())) {
                    throw new MarketCache.MissingQuote();
                }
                points.set(0, new Point(day, score, pending));
            } else {
                append(points, new Point(date, score, pending));
            }
            first = false;
            if (points.size() == 30) break;
        }
        if (points.size() < 2 || Double.parseDouble(previous.text()) != points.get(1).score()) {
            throw new MarketCache.MissingQuote();
        }
        String basis = stamp.group(5) + " KST · " + mode;
        if (estimate != null) basis += " (마감 후 변경 가능)";
        if (stamp.group(6) != null) basis += stamp.group(6);
        return new Series(points, gauge.group(2), Origin.APPNALY, basis, estimate);
    }

    // Appnaly classifies the raw score before rounding to one decimal. A boundary can have either label.
    private static void validateAppnalyRating(double score, String rating) {
        boolean matches = switch (rating) {
            case "극도의 공포", "극단적 공포" -> score <= 20;
            case "공포" -> score >= 20 && score <= 40;
            case "중립" -> score >= 40 && score <= 60;
            case "탐욕" -> score >= 60 && score <= 80;
            case "극도의 탐욕", "극단적 탐욕" -> score >= 80;
            default -> false;
        };
        if (!matches) throw new MarketCache.MissingQuote();
    }

    // The daily provider classifies the published score using different cutoffs from Appnaly.
    private static void validateDailyRating(double score, String rating) {
        boolean matches = switch (rating) {
            case "극도의 공포", "극단적 공포" -> score < 25;
            case "공포" -> score >= 25 && score < 45;
            case "중립" -> score >= 45 && score <= 55;
            case "탐욕" -> score > 55 && score <= 75;
            case "극도의 탐욕", "극단적 탐욕" -> score > 75;
            default -> false;
        };
        if (!matches) throw new MarketCache.MissingQuote();
    }

    private Series daily(byte[] xml) {
        var doc = Jsoup.parse(new String(xml, StandardCharsets.UTF_8), "", Parser.xmlParser());
        var points = new ArrayList<Point>();
        String rating = null;
        for (var item : doc.select("rss > channel > item")) {
            var title = ITEM.matcher(item.select("title").text());
            if (!title.matches()) throw new MarketCache.MissingQuote();
            var date = LocalDate.of(Integer.parseInt(title.group(1)), Integer.parseInt(title.group(2)), Integer.parseInt(title.group(3)));
            if (!item.select("link").text().equals("https://www.koreafeargreed.com/history/" + date)) {
                throw new MarketCache.MissingQuote();
            }
            var publication = item.selectFirst("pubDate");
            if (publication != null) {
                var time = ZonedDateTime.parse(publication.text(), DateTimeFormatter.RFC_1123_DATE_TIME);
                if (time.toInstant().isAfter(clock.instant()) || !time.withZoneSameInstant(clock.getZone()).toLocalDate().equals(date)) {
                    throw new MarketCache.MissingQuote();
                }
            }
            double score = Double.parseDouble(title.group(4));
            validateDailyRating(score, title.group(5));
            if (rating == null) rating = title.group(5);
            append(points, new Point(date, score));
            if (points.size() == 30) break;
        }
        if (points.isEmpty()) throw new MarketCache.MissingQuote();
        return new Series(points, rating, Origin.DAILY, "한국 기준 · 코스피 종가", null);
    }
}
