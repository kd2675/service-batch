package com.service.batch.service.market;

import com.fasterxml.jackson.databind.JsonNode;
import com.service.batch.service.ReportCache;
import com.service.batch.service.news.search.NewsLink;
import com.service.batch.service.news.search.RecentNewsQuery;
import com.service.batch.service.news.search.RecentNewsSearch;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import static com.service.batch.service.market.MarketText.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class StockReport {
    private final MarketClient client;
    private final RecentNewsSearch news;
    private final ReportCache<String> reports = new ReportCache<>(256, Duration.ofSeconds(15));
    private final MarketCache<JsonNode> quotes = new MarketCache<>(256, Duration.ofSeconds(15));
    private final ReportCache<JsonNode> sessions = new ReportCache<>(2, Duration.ofSeconds(60));
    private final ReportCache<JsonNode> searches = new ReportCache<>(256, Duration.ofMinutes(3));

    private record Stock(String name, String code, String symbol, boolean domestic) {
        String label() {
            return name + " (" + code + ")";
        }

        boolean matches(String input) {
            return input.equalsIgnoreCase(code) || input.equalsIgnoreCase(symbol)
                    || name.replace(" ", "").equalsIgnoreCase(input);
        }
    }

    public String render(String query) {
        if (query.isBlank() || query.length() > 60 || !query.matches("[가-힣a-zA-Z0-9 &.+_-]+")) {
            return "사용법 `$주식 삼성전자`, `$주식 005930`, `$주식 NVDA`";
        }
        try {
            String input = query.replaceFirst(" +5(?:거래일|일)?$", "").replace(" ", "").toUpperCase(Locale.ROOT);
            if (input.matches("BRK[.-][AB]")) input = input.replace(".", "").replace("-", "");
            return lookup(input);
        } catch (RuntimeException ex) {
            log.warn("종목 조회 실패 ({})", ex.getClass().getSimpleName());
            return "주식 시세를 조회하지 못했습니다. 잠시 후 다시 시도해 주세요.";
        }
    }

    private String lookup(String input) {
        List<Stock> stocks = new ArrayList<>();
        JsonNode items = searches.get(input, () -> client.search(input));
        if (!items.isArray()) throw new IllegalArgumentException("No items");
        for (JsonNode row : items) {
            String nation = row.path("nationCode").asText();
            String name = row.path("name").asText("");
            String symbol = row.path("reutersCode").asText("");
            String code = row.path("code").asText("");
            if (!"stock".equals(row.path("category").asText()) || name.isBlank() || code.isBlank()
                    || !symbol.matches("[A-Za-z0-9.-]{1,24}") || !List.of("USA", "KOR").contains(nation)) continue;
            stocks.add(new Stock(name, code, symbol, nation.equals("KOR")));
        }
        if (stocks.isEmpty()) return "국내·미국 종목을 찾지 못했습니다. 종목 코드나 티커를 확인해 주세요.";
        var exact = stocks.stream().filter(s -> s.matches(input)).distinct().toList();
        if (exact.size() != 1) {
            return "종목 코드로 다시 입력해 주세요.\n" + stocks.stream().limit(5)
                    .map(s -> "- " + s.label() + " · `$주식 " + s.code + "`").collect(Collectors.joining("\n"));
        }
        Stock stock = exact.getFirst();
        var quote = quotes.get(stock.symbol, () -> validatedQuote(stock), value -> !stale(value));
        // A cached response must never extend the lifetime of a fallback quote.
        if (quote.fallback()) return display(stock, quote);
        return reports.get(stock.symbol + ":" + quote.loaded(), () -> display(stock, quote));
    }

    private JsonNode validatedQuote(Stock stock) {
        var row = client.quote(stock.symbol, stock.domestic);
        if (!stock.symbol.equals(row.path("reutersCode").asText())
                || (!stock.domestic && !"USD".equals(row.path("currencyType").path("code").asText()))) {
            throw new IllegalArgumentException("Unexpected instrument");
        }
        price(row);
        change(row);
        return row;
    }

    private String display(Stock stock, MarketCache.Snapshot<JsonNode> quote) {
        var row = quote.value();
        var unit = stock.domestic ? "원" : "달러";
        var price = price(row);
        String keyword = row.path("isEtf").asBoolean() && !stock.domestic ? stock.code : stock.name;
        var articles = part("관련 뉴스", () -> headlines(keyword));
        var trend = part("최근 추세", () -> trend(stock, row, price));
        String status = switch (row.path("marketStatus").asText()) {
            case "CLOSE", "CLOSED" -> "장 마감";
            case "OPEN" -> quote.fallback() || stale(row) ? "최근 시세" : "장중";
            default -> "최근 시세";
        };
        String volume = stock.domestic ? "" : volume(row.path("accumulatedTradingVolumeRaw")) + " · ";
        String extended = stock.domestic || quote.fallback() ? "" : extended(row);
        return quote.notice() + "**" + stock.label() + " · " + money(price, unit) + " (" + change(row) + ")**\n"
                + time(row) + " · " + status + extended + "\n" + volume + trend.join() + "\n" + articles.join() + "\n" + SOURCE;
    }

    private static String extended(JsonNode row) {
        var extra = row.path("overMarketPriceInfo");
        if (!"OPEN".equals(extra.path("overMarketStatus").asText())) return "";
        String session = switch (extra.path("tradingSessionType").asText()) {
            case "PRE_MARKET", "PRE" -> "프리마켓";
            case "AFTER_MARKET", "POST_MARKET", "AFTER" -> "애프터마켓";
            case "OVERNIGHT" -> "야간 거래";
            default -> "";
        };
        if (session.isEmpty()) return "";
        try {
            var regular = OffsetDateTime.parse(row.path("localTradedAt").asText());
            var traded = OffsetDateTime.parse(extra.path("localTradedAt").asText());
            BigDecimal last = number(extra, "overPrice");
            if (last.signum() <= 0 || !traded.isAfter(regular)
                    || stale(traded.toInstant(), true)) return "";
            return "\n" + session + " " + money(last, "달러") + " (" + change(extra) + ") · " + time(extra);
        } catch (RuntimeException ex) {
            return "";
        }
    }

    private static String volume(JsonNode value) {
        String digits = value.asText().replace(",", "");
        return "거래량 " + (digits.matches("[0-9]{1,18}") ? String.format(Locale.US, "%,d주", Long.parseLong(digits)) : UNAVAILABLE);
    }

    private String trend(Stock stock, JsonNode quote, BigDecimal current) {
        var rows = client.history(stock.symbol, stock.domestic);
        LocalDate date = LocalDate.parse(quote.path("localTradedAt").asText().substring(0, 10));
        if (!rows.isArray() || rows.isEmpty() || !date.equals(day(rows.get(0)))) return "최근 추세 " + UNAVAILABLE;
        String result = stock.domestic ? volume(rows.get(0).path("accumulatedTradingVolume")) + " · " : "";
        if (rows.size() < 6) return result + "5거래일 비교 불가";
        for (int i = 1; i <= 5; i++) {
            if (!day(rows.get(i)).isBefore(day(rows.get(i - 1)))) return result + "5거래일 비교 불가";
        }
        // A split or a missing trading session makes the raw price ratio misleading.
        for (int i = 0; i < 5; i++) {
            JsonNode day = rows.get(i);
            if (!day.hasNonNull("compareToPreviousClosePrice")) continue;
            var reference = price(day).subtract(number(day, "compareToPreviousClosePrice"));
            var prior = price(rows.get(i + 1));
            // Providers can use a different closing auction. Flag large discontinuities, not tick differences.
            if (reference.subtract(prior).abs().compareTo(prior.movePointLeft(1)) >= 0) {
                return result + "5거래일 비교 보류 (기준가 불일치)";
            }
        }
        // Match each local trading date, including the starting session, to the market index.
        try {
            JsonNode index = sessions.get(stock.domestic ? "KOSPI" : "NASDAQ", () -> client.sessions(stock.domestic));
            if (index == null || !index.isArray() || index.size() < 6) return result + "5거래일 비교 보류 (거래일 자료 부족)";
            for (int i = 0; i <= 5; i++) {
                if (!day(rows.get(i)).equals(day(index.get(i)))) return result + "5거래일 비교 보류 (거래일 불일치)";
            }
        } catch (RuntimeException ex) {
            return result + "5거래일 비교 보류 (거래일 확인 불가)";
        }
        var previous = price(rows.get(5));
        var ratio = current.subtract(previous).movePointRight(2).divide(previous, 2, RoundingMode.HALF_UP);
        return result + String.format(Locale.US, "5거래일 전 대비 %+.2f%% (%s 종가 기준)", ratio, day(rows.get(5)));
    }

    private LocalDate day(JsonNode row) {
        return LocalDate.parse(row.path("localTradedAt").asText().substring(0, 10));
    }

    private String headlines(String name) {
        var articles = news.marketHeadlines(new RecentNewsQuery(name, List.of(name), 0, 3));
        String links = articles.stream().filter(a -> a.getPubDate() != null && a.getTitle() != null)
                .map(a -> "- " + NewsLink.format(a.getPubDate(), a.getTitle(), a.getLink()))
                .collect(Collectors.joining("\n"));
        return links.isBlank() ? "관련 뉴스 없음" : "**관련 뉴스**\n" + links;
    }
}
