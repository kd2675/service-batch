package com.service.batch.service.kospi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.service.batch.service.news.search.RecentNewsQuery;
import com.service.batch.service.news.search.RecentNewsSearch;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.service.batch.service.kospi.KospiTrend.number;
import static com.service.batch.service.kospi.KospiTrend.percent;

@Service
@RequiredArgsConstructor
@Slf4j
public class KospiReport {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter SHORT = DateTimeFormatter.ofPattern("MM/dd HH:mm");
    private static final String UNAVAILABLE = "확인 불가";
    private final NaverMarket market;
    private final RecentNewsSearch news;

    public String render(String period) {
        if (!List.of("", "5", "30").contains(period)) {
            return "사용법 `$k` (종합 시황), `$k 5` 또는 `$k 30` (거래일 기준)";
        }
        boolean overview = period.isEmpty();
        int count = "5".equals(period) ? 5 : 30;
        var quote = fetch("코스피", () -> market.index("KOSPI"));
        var prices = fetch("일별 지수", () -> market.prices(1));
        var older = overview ? fetch("이전 지수", () -> market.prices(2)) : CompletableFuture.<JsonNode>completedFuture(null);
        var indicators = fetch("시장 동향", market::indicators);
        var kosdaq = fetch("코스닥", () -> related(market.index("KOSDAQ"), ""));
        var dollar = fetch("환율", () -> related(market.dollar(), "원"));
        var headlines = fetch("뉴스", this::headlines);

        try {
            JsonNode index = quote.join();
            if (index == null || !index.isObject()) return "코스피 시세를 조회하지 못했습니다. 잠시 후 다시 시도해 주세요.";
            OffsetDateTime time = time(index);
            double current = number(index, "closePrice");
            double delta = number(index, "compareToPreviousClosePrice");
            if (current <= 0 || current <= delta) throw new IllegalArgumentException("Invalid quote");
            String status = switch (index.path("marketStatus").asText()) {
                case "OPEN" -> "장중";
                case "CLOSE", "CLOSED" -> "장 마감";
                case "PREOPEN", "BEFORE" -> "장 시작 전";
                default -> "최근 시세";
            };
            String header = String.format(Locale.US, "**코스피 %,.2f (%+,.2f · %s)**\n%s KST · %s · 전일 종가 %,.2f",
                    current, delta, percent(current, current - delta), TIME.format(time), status, current - delta);
            String date = time.toLocalDate().format(DateTimeFormatter.BASIC_ISO_DATE);
            JsonNode stats = Objects.requireNonNullElse(indicators.join(), MissingNode.getInstance());
            JsonNode daily = prices.join();
            String trend = optional(() -> {
                var history = new KospiTrend(time.toLocalDate(), current, daily, older.join());
                String summary = overview ? "5일 " + history.change(5) + " · 20일 " + history.change(20)
                        + " · 60일 " + history.change(60) + "\n" : "";
                return summary + history.chart(count, !overview);
            });
            return String.join("\n", header,
                    "시가·고가·저가 " + optional(() -> range(daily, time, current)),
                    "순매수(억원) " + optional(() -> flow(stats.path("dealTrendInfo"), date)),
                    "종목 수 " + optional(() -> breadth(stats, date)),
                    "", "**거래일 추세**", trend,
                    "", "코스닥 " + value(kosdaq) + " · 원/달러 " + value(dollar),
                    "**코스피 관련 뉴스**", value(headlines),
                    "[네이버 증권](https://m.stock.naver.com/domestic/index/KOSPI/total) · 시세 및 수급은 지연될 수 있습니다.");
        } catch (RuntimeException e) {
            log.warn("코스피 시세 처리 실패", e);
            return "코스피 시세를 확인할 수 없습니다.";
        }
    }

    private static OffsetDateTime time(JsonNode node) {
        return OffsetDateTime.parse(node.path("localTradedAt").asText())
                .atZoneSameInstant(ZoneId.of("Asia/Seoul")).toOffsetDateTime();
    }

    private static String range(JsonNode daily, OffsetDateTime time, double current) {
        if (daily == null || daily.isEmpty()) return UNAVAILABLE;
        JsonNode row = daily.path(0);
        if (!time.toLocalDate().toString().equals(row.path("localTradedAt").asText())) return UNAVAILABLE;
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

    private static String related(JsonNode node, String unit) {
        if (node == null || number(node, "closePrice") <= 0) return UNAVAILABLE;
        return String.format(Locale.US, "%,.2f%s (%+.2f%%, %s)", number(node, "closePrice"), unit,
                number(node, "fluctuationsRatio"), SHORT.format(time(node)));
    }

    private String headlines() {
        var query = new RecentNewsQuery("코스피", List.of("코스피"), 0, 3);
        String articles = news.marketHeadlines(query).stream()
                .filter(n -> n.getTitle() != null && n.getPubDate() != null && n.getLink() != null)
                .filter(n -> n.getLink().matches("https?://[^\\s<>]+"))
                .map(n -> "- " + SHORT.format(n.getPubDate()) + " [" + n.getTitle().replaceAll("[\\[\\]\\\\@\\r\\n]", " ")
                        + "](" + n.getLink().replace("(", "%28").replace(")", "%29") + ")")
                .collect(Collectors.joining("\n"));
        return articles.isBlank() ? "검색된 기사가 없습니다." : articles;
    }

    private static <T> CompletableFuture<T> fetch(String name, Supplier<T> task) {
        return CompletableFuture.supplyAsync(task, Thread::startVirtualThread)
                .orTimeout(3, TimeUnit.SECONDS).exceptionally(e -> {
                    log.warn("코스피 {} 조회 실패: {}", name, e.getMessage());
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
