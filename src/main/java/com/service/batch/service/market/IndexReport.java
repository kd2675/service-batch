package com.service.batch.service.market;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.service.batch.service.news.search.NewsLink;
import com.service.batch.service.news.search.RecentNewsQuery;
import com.service.batch.service.news.search.RecentNewsSearch;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.service.batch.service.market.IndexTrend.percent;
import static com.service.batch.service.market.MarketIndex.KOSPI;
import static com.service.batch.service.market.MarketText.UNAVAILABLE;

@Service
@RequiredArgsConstructor
@Slf4j
public class IndexReport {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter SHORT = DateTimeFormatter.ofPattern("MM/dd HH:mm").withZone(MarketText.KST.getZone());
    private final MarketClient market;
    private final RecentNewsSearch news;
    private final FearGreedReport sentiment = new FearGreedReport(Clock.systemUTC());
    private final VixReport vix = new VixReport(Clock.systemUTC());
    private final VKospiReport vkospi = new VKospiReport(Clock.systemUTC());

    public String render(MarketIndex index, String period) {
        if (index == MarketIndex.US_SENTIMENT || index == MarketIndex.KR_SENTIMENT) {
            return sentiment.render(market, index, period);
        }
        if (index == MarketIndex.VIX) return vix.render(market, period);
        if (index == MarketIndex.VKOSPI) return vkospi.render(market, period);
        if (!List.of("", "5", "30").contains(period)) {
            String command = index == KOSPI ? "$k" : "$e";
            return "사용법 `" + command + "` (종합 시황), `" + command + " 5` 또는 `" + command + " 30` (거래일 기준)";
        }
        boolean overview = period.isEmpty();
        int count = "5".equals(period) ? 5 : 30;
        var quote = fetch(index.label, () -> market.index(index.symbol));
        var prices = fetch("일별 지수", () -> market.indexPrices(index, 1));
        var older = overview ? fetch("이전 지수", () -> market.indexPrices(index, 2)) : CompletableFuture.<JsonNode>completedFuture(null);
        var indicators = index == KOSPI ? fetch("시장 동향", market::kospiIndicators) : null;
        var peers = index == KOSPI
                ? List.of(peer("코스닥", "KOSDAQ"))
                : List.of(peer("S&P 500", ".INX"), peer("다우존스", ".DJI"));
        var dollar = fetch("환율", () -> related(market.exchange("USD"), "원"));
        var headlines = fetch("뉴스", () -> headlines(index.keyword));

        try {
            JsonNode row = quote.join();
            if (row == null || !row.isObject()) return index.label + " 시세를 조회하지 못했습니다. 잠시 후 다시 시도해 주세요.";
            if (!index.symbol.equals(row.path("reutersCode").asText(index.symbol))) {
                throw new IllegalArgumentException("Unexpected index symbol");
            }
            var timestamp = OffsetDateTime.parse(row.path("localTradedAt").asText());
            var day = timestamp.atZoneSameInstant(index.zone).toLocalDate();
            double current = number(row, "closePrice");
            double delta = number(row, "compareToPreviousClosePrice");
            if (current <= 0 || current <= delta) throw new IllegalArgumentException("Invalid quote");
            String status = switch (row.path("marketStatus").asText()) {
                case "OPEN" -> "장중";
                case "CLOSE", "CLOSED" -> "장 마감";
                case "PREOPEN", "BEFORE" -> "장 시작 전";
                default -> "최근 시세";
            };
            String time = MarketText.KST.format(timestamp) + " KST";
            if (index != KOSPI) time = TIME.format(timestamp.atZoneSameInstant(index.zone)) + " 뉴욕 · " + time;
            var lines = new StringJoiner("\n");
            lines.add(String.format(Locale.US, "**%s %,.2f (%+,.2f · %s)**", index.label,
                    current, delta, percent(current, current - delta)));
            lines.add(String.format(Locale.US, "%s · %s · 전일 종가 %,.2f", time, status, current - delta));
            JsonNode daily = prices.join();
            lines.add("시가·고가·저가 " + optional(() -> range(index, daily, day, current)));
            if (indicators != null) {
                String date = day.format(DateTimeFormatter.BASIC_ISO_DATE);
                JsonNode stats = Objects.requireNonNullElse(indicators.join(), MissingNode.getInstance());
                lines.add("순매수(억원) " + optional(() -> flow(stats.path("dealTrendInfo"), date)));
                lines.add("종목 수 " + optional(() -> breadth(stats, date)));
            }
            lines.add("").add("**거래일 추세**").add(optional(() -> {
                var history = new IndexTrend(index, day, current, daily, older.join());
                String summary = overview ? "5일 " + history.change(5) + " · 20일 " + history.change(20)
                        + " · 60일 " + history.change(60) + "\n" : "";
                return summary + history.chart(count, !overview);
            }));
            lines.add("");
            String exchange = "원/달러 " + value(dollar);
            if (index == KOSPI) {
                lines.add(peers.getFirst().join() + " · " + exchange);
            } else {
                for (var peer : peers) lines.add(peer.join());
                lines.add(exchange);
            }
            lines.add("**" + index.keyword + " 관련 뉴스**").add(value(headlines));
            String note = index == KOSPI ? "시세 및 수급은 지연될 수 있습니다."
                    : "추세는 뉴욕 거래일 기준 · 시세 지연 가능";
            lines.add("[네이버 증권](" + index.source + ") · " + note);
            return lines.toString();
        } catch (RuntimeException e) {
            log.warn("{} 시세 처리 실패", index.label, e);
            return index.label + " 시세를 확인할 수 없습니다.";
        }
    }

    private static double number(JsonNode node, String key) {
        double value = MarketText.number(node, key).doubleValue();
        if (!Double.isFinite(value)) throw new IllegalArgumentException(key);
        return value;
    }

    private static String range(MarketIndex index, JsonNode daily, LocalDate day, double current) {
        if (daily == null || daily.isEmpty()) return UNAVAILABLE;
        JsonNode row = daily.path(0);
        if (!day.equals(index.tradingDay(row))) return UNAVAILABLE;
        double open = number(row, "openPrice");
        double high = number(row, "highPrice");
        double low = number(row, "lowPrice");
        if (low <= 0 || open < low || open > high) return UNAVAILABLE;
        return String.format(Locale.US, "%,.2f / %,.2f / %,.2f · 시가 대비 %s",
                open, Math.max(current, high), Math.min(current, low), percent(current, open));
    }

    private static String flow(JsonNode flow, String date) {
        if (!date.equals(flow.path("bizdate").asText())) return UNAVAILABLE;
        return String.format(Locale.US, "개인 %+,.0f · 외국인 %+,.0f · 기관 %+,.0f",
                number(flow, "personalValue"), number(flow, "foreignValue"), number(flow, "institutionalValue"));
    }

    private static String breadth(JsonNode stats, String date) {
        if (!date.equals(stats.path("dealTrendInfo").path("bizdate").asText())) return UNAVAILABLE;
        JsonNode counts = stats.path("upDownStockInfo");
        return String.format(Locale.US, "상승 %,.0f · 하락 %,.0f · 보합 %,.0f",
                number(counts, "riseCount"), number(counts, "fallCount"), number(counts, "steadyCount"));
    }

    private CompletableFuture<String> peer(String label, String symbol) {
        return MarketText.part(label, () -> label + " " + related(market.index(symbol), ""));
    }

    private static String related(JsonNode node, String unit) {
        if (node == null || number(node, "closePrice") <= 0) return UNAVAILABLE;
        var time = OffsetDateTime.parse(node.path("localTradedAt").asText());
        return String.format(Locale.US, "%,.2f%s (%+.2f%%, %s)", number(node, "closePrice"), unit,
                number(node, "fluctuationsRatio"), SHORT.format(time));
    }

    private String headlines(String keyword) {
        var query = new RecentNewsQuery(keyword, List.of(keyword), 0, 3);
        String articles = news.marketHeadlines(query).stream()
                .filter(n -> n.getTitle() != null && n.getPubDate() != null && n.getLink() != null)
                .map(n -> "- " + NewsLink.format(n.getPubDate(), n.getTitle(), n.getLink()))
                .collect(Collectors.joining("\n"));
        return articles.isBlank() ? "검색된 기사가 없습니다." : articles;
    }

    static <T> CompletableFuture<T> fetch(String name, Supplier<T> task) {
        return CompletableFuture.supplyAsync(task, Thread::startVirtualThread)
                .orTimeout(3, TimeUnit.SECONDS).exceptionally(e -> {
                    log.warn("{} 조회 실패: {}", name, e.getClass().getSimpleName());
                    return null;
                });
    }

    private static String value(CompletableFuture<String> result) {
        return Objects.requireNonNullElse(result.join(), UNAVAILABLE);
    }

    private static String optional(Supplier<String> section) {
        try {
            return section.get();
        } catch (RuntimeException e) {
            return UNAVAILABLE;
        }
    }
}
