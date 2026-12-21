package com.service.batch.service.market;

import com.fasterxml.jackson.databind.JsonNode;
import com.service.batch.service.ReportCache;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

import static com.service.batch.service.market.MarketIndex.VIX;
import static com.service.batch.service.market.MarketText.UNAVAILABLE;

final class VixReport {
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final Duration TTL = Duration.ofSeconds(45);
    private static final String SOURCES = "[네이버 증권](" + VIX.source + ") · [Cboe 지수 설명](https://www.cboe.com/tradable_products/vix/faqs)";
    private final MarketCache<Quote> quotes = new MarketCache<>(1, TTL);
    private final ReportCache<JsonNode> history = new ReportCache<>(1, TTL);
    private final Clock clock;

    VixReport(Clock clock) {
        this.clock = clock;
    }

    String render(MarketClient client, String period) {
        if (!List.of("", "5", "30").contains(period)) {
            return "사용법 `$공포지수`, `$공포지수 5`, `$공포지수 30` (뉴욕 거래일 기준) · 국내 `$공포지수 코스피`";
        }
        var quote = IndexReport.fetch("VIX", () -> quotes.get(VIX.symbol,
                () -> parse(client.index(VIX.symbol)), q -> !q.delayed(clock.instant())));
        var prices = IndexReport.fetch("VIX 일별 지수", () -> history.get(VIX.symbol, () -> {
            var rows = client.indexPrices(VIX, 1);
            if (rows == null || !rows.isArray() || rows.isEmpty()) throw new MarketCache.MissingQuote();
            return rows;
        }));
        var snapshot = quote.join();
        if (snapshot == null) return "미국 공포지수 VIX 시세 확인 불가\n" + SOURCES;
        var q = snapshot.value();
        var lines = new StringJoiner("\n");
        lines.add(snapshot.notice() + headline("미국 공포지수 VIX", q.price, q.previous));
        lines.add(LOCAL.format(q.time) + " 뉴욕 · " + MarketText.KST.format(q.time) + " KST");
        lines.add(q.status() + " · " + q.delay + (q.delayed(clock.instant()) ? " · ⚠ 갱신 지연 또는 휴장" : ""));

        var trend = new IndexTrend(VIX, q.time.toLocalDate(), q.price.doubleValue(), prices.join());
        lines.add(details("S&P 500", q.price.doubleValue(), period, trend.matchesPrevious(q.previous) ? trend : null));
        return lines.add(SOURCES).toString();
    }

    static String headline(String label, BigDecimal price, BigDecimal previous) {
        if (previous == null) return String.format(Locale.US, "**%s %.2f** · 전일 대비 확인 불가", label, price);
        return String.format(Locale.US, "**%s %.2f** · 전일 대비 %+.2fp (%s)", label,
                price, price.subtract(previous), IndexTrend.percent(price.doubleValue(), previous.doubleValue()));
    }

    static String details(String underlying, double value, String period, IndexTrend trend) {
        var lines = new StringJoiner("\n");
        int count = "30".equals(period) ? 30 : 5;
        lines.add("");
        if (trend != null) {
            lines.add(comparison(value, trend.priorCloses(20)));
            lines.add(trend.chart(count, !period.isEmpty()));
        } else {
            lines.add("직전 20거래일 평균 및 " + count + "거래일 추세 " + UNAVAILABLE);
        }

        // Both volatility indices are annualized. Scale by calendar days, not trading days.
        lines.add("").add(String.format(Locale.US, "%s 향후 30일 예상 변동폭 약 **±%.2f%%** (1표준편차)",
                underlying, value * Math.sqrt(30.0 / 365)));
        lines.add("변동폭은 상승·하락 방향이나 최대 손실을 뜻하지 않습니다.");
        return lines.toString();
    }

    private static String comparison(double value, List<Double> prior) {
        if (prior.isEmpty()) return "직전 20거래일 평균 " + UNAVAILABLE;
        var stats = prior.stream().mapToDouble(Double::doubleValue).summaryStatistics();
        String position = value > stats.getMax() ? " · 최고치 초과" : value < stats.getMin() ? " · 최저치 미만" : "";
        return String.format(Locale.US, "직전 20거래일 평균 %.2f · 평균 대비 %s\n20일 종가 범위 %.2f ~ %.2f%s",
                stats.getAverage(), IndexTrend.percent(value, stats.getAverage()), stats.getMin(), stats.getMax(), position);
    }

    private Quote parse(JsonNode row) {
        if (!VIX.symbol.equals(row.path("reutersCode").asText())) throw new IllegalArgumentException("Unexpected VIX symbol");
        var time = OffsetDateTime.parse(row.path("localTradedAt").asText()).atZoneSameInstant(VIX.zone);
        var age = Duration.between(time.toInstant(), clock.instant());
        if (time.getDayOfWeek().getValue() > 5 || age.compareTo(Duration.ofMinutes(-5)) < 0
                || age.compareTo(Duration.ofDays(7)) > 0) {
            throw new IllegalArgumentException("Invalid VIX timestamp");
        }
        var price = MarketText.price(row);
        var previous = price.subtract(MarketText.number(row, "compareToPreviousClosePrice"));
        if (previous.signum() <= 0 || !Double.isFinite(price.doubleValue()) || !Double.isFinite(previous.doubleValue())) {
            throw new IllegalArgumentException("Invalid VIX price");
        }
        int minutes = row.path("delayTime").asInt(-1);
        return new Quote(time, price, previous, row.path("marketStatus").asText(),
                minutes > 0 ? minutes + "분 지연" : "시세 지연 가능");
    }

    private record Quote(ZonedDateTime time, BigDecimal price, BigDecimal previous, String marketStatus, String delay) {
        String status() {
            return switch (marketStatus) {
                case "OPEN" -> "장중";
                case "CLOSE", "CLOSED" -> "장 마감";
                case "PREOPEN", "BEFORE" -> "장 시작 전";
                default -> "최근 시세";
            };
        }

        boolean delayed(Instant now) {
            if ("OPEN".equals(marketStatus)) return time.toInstant().isBefore(now.minus(Duration.ofMinutes(30)));
            // Allow the previous close until 10:00 ET. A holiday can also explain a missing weekday.
            var local = now.atZone(VIX.zone);
            var day = local.toLocalDate();
            if (local.getHour() < 10) day = day.minusDays(1);
            while (day.getDayOfWeek().getValue() > 5) day = day.minusDays(1);
            return time.toLocalDate().isBefore(day);
        }
    }
}
