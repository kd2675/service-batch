package com.service.batch.service.market;

import com.fasterxml.jackson.databind.JsonNode;
import com.service.batch.service.ReportCache;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.service.batch.service.market.MarketRanking.Market.*;
import static com.service.batch.service.market.MarketText.*;

@Service
@RequiredArgsConstructor
public class MarketReport {
    private static final String CURRENCY = "(달러|엔|유로|위안|USD|JPY|EUR|CNY)";
    private static final String AMOUNT = "([0-9]{1,12}(?:[.][0-9]{1,4})?|[0-9]{1,3}(?:,[0-9]{3}){1,3}(?:[.][0-9]{1,4})?)(만?)";
    private static final Pattern AMOUNT_FIRST = Pattern.compile("(?:" + AMOUNT + ")? *" + CURRENCY);
    private static final Pattern UNIT_FIRST = Pattern.compile(CURRENCY + " *" + AMOUNT);
    private static final Pattern WON_FIRST = Pattern.compile(AMOUNT + "원 *(?:" + CURRENCY + ")?");
    private final MarketClient client;
    private final MarketCache<JsonNode> currencyCache = new MarketCache<>(4, Duration.ofSeconds(45));
    private final MarketCache<JsonNode> metalsCache = new MarketCache<>(3, Duration.ofSeconds(45));
    private final ReportCache<JsonNode> metals = new ReportCache<>(1, Duration.ofSeconds(45));
    private final MarketRanking ranking = new MarketRanking();

    public String exchange() {
        return "**원화 환율 · 하나은행 고시**\n" + lines(List.of(
                currency("USD", "미국 1달러"), currency("JPY", "일본 100엔"),
                currency("EUR", "유럽 1유로"), currency("CNY", "중국 1위안"))) + "\n" + SOURCE;
    }

    public String convert(String arguments) {
        String input = arguments.strip().toUpperCase(Locale.ROOT);
        String usage = "사용법 `$환율`, `$환율 USD 100`, `$환율 1만엔`, `$환율 10만원 달러`";
        var won = WON_FIRST.matcher(input);
        var amountFirst = AMOUNT_FIRST.matcher(input);
        var unitFirst = UNIT_FIRST.matcher(input);
        String unitName;
        BigDecimal amount;
        boolean fromWon = won.matches();
        if (fromWon) {
            unitName = won.group(3);
            amount = amount(won.group(1), won.group(2));
        } else if (amountFirst.matches()) {
            unitName = amountFirst.group(3);
            amount = amountFirst.group(1) == null ? null : amount(amountFirst.group(1), amountFirst.group(2));
        } else if (unitFirst.matches()) {
            unitName = unitFirst.group(1);
            amount = amount(unitFirst.group(2), unitFirst.group(3));
        } else {
            return usage;
        }
        if (amount != null && amount.signum() <= 0) return usage;
        if (unitName == null) {
            return lines(List.of("USD", "JPY", "EUR", "CNY").stream()
                    .map(symbol -> part(symbol, () -> conversion(symbol, amount, true))).toList()) + "\n" + SOURCE;
        }
        String symbol = switch (unitName) {
            case "달러", "USD" -> "USD";
            case "엔", "JPY" -> "JPY";
            case "유로", "EUR" -> "EUR";
            default -> "CNY";
        };
        return conversion(symbol, amount, fromWon) + "\n" + SOURCE;
    }

    private static BigDecimal amount(String digits, String multiplier) {
        BigDecimal value = new BigDecimal(digits.replace(",", ""));
        return "만".equals(multiplier) ? value.movePointRight(4) : value;
    }

    private String conversion(String symbol, BigDecimal amount, boolean fromWon) {
        BigDecimal unit = symbol.equals("JPY") ? BigDecimal.valueOf(100) : BigDecimal.ONE;
        if (amount == null) amount = unit;
        try {
            var quote = rate(symbol);
            var row = quote.value();
            var converted = fromWon ? amount.multiply(unit).divide(price(row), 4, RoundingMode.HALF_UP)
                    : price(row).multiply(amount).divide(unit, 2, RoundingMode.HALF_UP);
            String display = converted.signum() == 0 ? (fromWon ? "0.0001 " + symbol : "0.01원") + " 미만"
                    : money(converted, fromWon ? " " + symbol : "원");
            return quote.notice() + amount.toPlainString() + (fromWon ? "원" : " " + symbol) + " ≈ **" + display + "**\n"
                    + unit + " " + symbol + "당 " + money(price(row), "원") + " · " + time(row)
                    + " · 환전 수수료 제외";
        } catch (RuntimeException e) {
            return symbol + " 환율 확인 불가";
        }
    }

    private MarketCache.Snapshot<JsonNode> rate(String symbol) {
        return currencyCache.get(symbol, () -> {
            var row = client.exchange(symbol);
            if (row == null || row.isMissingNode()) throw new MarketCache.MissingQuote();
            if (!symbol.equals(row.path("exchangeCode").asText())) throw new IllegalArgumentException(symbol);
            price(row);
            change(row);
            return row;
        }, row -> !stale(row));
    }

    private CompletableFuture<String> currency(String symbol, String label) {
        return part(label, () -> {
            var quote = rate(symbol);
            var row = quote.value();
            return quote.notice() + label + " **" + money(price(row), "원") + "** (" + change(row) + ") · " + time(row);
        });
    }

    private static String lines(List<CompletableFuture<String>> rows) {
        return rows.stream().map(CompletableFuture::join).collect(Collectors.joining("\n"));
    }

    public String gold() {
        JsonNode data;
        try {
            data = metals.get("gold", client::metals);
        } catch (RuntimeException failure) {
            if (!MarketCache.temporary(failure)) return "금·은 시세를 조회하지 못했습니다.";
            data = null;
        }
        return "**국내 금 · 국제 금·은 선물**\n" + lines(List.of(
                metal(data, "M04020000", "국내 금 1g"),
                metal(data, "GCcv1", "국제 금"), metal(data, "SIcv1", "국제 은")))
                + "\n한 돈은 단순 환산액이며 부가세·세공비·매매 수수료는 반영하지 않습니다.\n" + SOURCE;
    }

    private CompletableFuture<String> metal(JsonNode data, String code, String label) {
        return part(label, () -> {
            boolean domestic = code.equals("M04020000");
            var quote = metalsCache.get(code, () -> {
                if (data == null) throw new MarketCache.MissingQuote();
                for (JsonNode row : data) {
                    if (!code.equals(row.path("reutersCode").asText())) continue;
                    if (!(domestic ? "원/g" : "USD/OZS").equals(row.path("unit").asText())) throw new IllegalArgumentException(code);
                    price(row);
                    change(row);
                    return row;
                }
                throw new MarketCache.MissingQuote();
            }, row -> !stale(row));
            var row = quote.value();
            var value = price(row);
            String display = money(value, domestic ? "원" : "달러/트로이온스");
            String detail = domestic ? "\n한 돈(3.75g) 약 " + money(value.multiply(new BigDecimal("3.75"))
                    .setScale(0, RoundingMode.HALF_UP), "원") : " · " + row.path("delayTimeName").asText("");
            return quote.notice() + label + " **" + display + "** (" + change(row) + ") · " + time(row) + detail;
        });
    }

    public String movers() {
        return "**코스피·코스닥 급등락 · 거래대금 순**\n전일 대비 ±10% 이상 · 거래대금 100억원 이상 · 상승·하락 각 최대 10종목\n\n"
                + domesticMovers() + "\n\nETF·ETN·스팩 제외 · 시장별 등락률은 `$급등 전체`\n" + SOURCE;
    }

    public String movers(String market) {
        return switch (market.strip().toUpperCase(Locale.ROOT)) {
            case "", "거래대금" -> movers();
            case "코스피", "KOSPI" -> byMarket(List.of(KOSPI));
            case "코스닥", "KOSDAQ" -> byMarket(List.of(KOSDAQ));
            case "나스닥", "NASDAQ" -> byMarket(List.of(NASDAQ));
            case "전체" -> byMarket(List.of(KOSPI, KOSDAQ, NASDAQ));
            default -> "사용법 `$급등`, `$급등 거래대금`, `$급등 코스피`, `$급등 코스닥`, `$급등 나스닥`, `$급등 전체`";
        };
    }

    private String domesticMovers() {
        var rising = part("국내 상승", () -> ranking.domestic(client, true));
        var falling = part("국내 하락", () -> ranking.domestic(client, false));
        return rising.join() + "\n\n" + falling.join();
    }

    private String byMarket(List<MarketRanking.Market> markets) {
        var sections = new ArrayList<CompletableFuture<String>>();
        for (var market : markets) {
            for (boolean up : List.of(true, false)) {
                String label = market.label + (up ? " 상승" : " 하락");
                sections.add(part(label, () -> ranking.render(client, market, up, label)));
            }
        }
        return "**전일 대비 상승·하락률 상위 각 최대 10종목**\n\n"
                + sections.stream().map(CompletableFuture::join).collect(Collectors.joining("\n\n"))
                + (markets.contains(KOSPI) || markets.contains(KOSDAQ) ? "\n\n국내 ETF·ETN·스팩 제외" : "")
                + (markets.contains(NASDAQ) ? "\n나스닥은 방향별 상위 20개 중 보통주·우선주·ADR만 집계" : "")
                + "\n" + SOURCE;
    }
}
