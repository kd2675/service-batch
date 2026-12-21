package com.service.batch.service.market;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.service.batch.service.ReportCache;
import com.service.batch.service.market.IndexTrend.Close;
import org.jsoup.Jsoup;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

import static com.service.batch.service.market.MarketIndex.VKOSPI;

/** Published KRX daily observations, never an intraday price or realized volatility. */
final class VKospiReport {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SOURCES = "[Macro Dashboard · KRX 일별 종가](" + VKOSPI.source + ")"
            + " · [네이버 증권 거래일](" + MarketIndex.KOSPI.source + ")";
    private final ReportCache<List<Close>> observations = new ReportCache<>(1, Duration.ofMinutes(15));
    private final ReportCache<List<LocalDate>> sessions = new ReportCache<>(1, Duration.ofMinutes(5));
    private final Clock clock;

    VKospiReport(Clock clock) {
        this.clock = clock.withZone(VKOSPI.zone);
    }

    String render(MarketClient client, String period) {
        if (!List.of("", "5", "30").contains(period)) {
            return "사용법 `$공포지수 코스피`, `$공포지수 코스피 5`, `$공포지수 코스피 30` (국내 거래일 기준)";
        }
        var series = IndexReport.fetch("VKOSPI", () -> observations.get(VKOSPI.symbol, () -> parse(client.vkospiPage())));
        var calendar = IndexReport.fetch("코스피 거래일", () -> sessions.get("KOSPI", () -> tradingDays(client.kospiTradingDays())));
        var closes = series.join();
        if (closes == null || !recent(closes.getFirst().date())) {
            return "코스피 공포지수 VKOSPI 종가 확인 불가\n" + SOURCES;
        }
        var latest = closes.getFirst();
        var dates = calendar.join();
        int lag = dates == null ? -1 : dates.indexOf(latest.date());
        if (dates != null && lag < 0 && latest.date().isBefore(dates.getFirst())) {
            return "코스피 공포지수 VKOSPI 기준일이 코스피 거래일과 일치하지 않습니다.\n" + SOURCES;
        }
        int matched = 0;
        if (lag >= 0) {
            while (matched < closes.size() && lag + matched < dates.size()
                    && closes.get(matched).date().equals(dates.get(lag + matched))) matched++;
        }
        var lines = new StringJoiner("\n");
        lines.add(VixReport.headline("코스피 공포지수 VKOSPI", latest.price(), matched >= 2 ? closes.get(1).price() : null));
        lines.add(latest.date() + " 종가 · 한국시간 · 일별 갱신");
        if (lag < 0) lines.add("⚠ 코스피 거래일 대조 불가");
        if (lag > 0) lines.add("최근 코스피 거래일(" + dates.getFirst() + ")보다 " + lag + "거래일 전 자료");
        var trend = matched >= 2 ? new IndexTrend(closes.subList(0, matched)) : null;
        lines.add(VixReport.details("코스피 200", latest.price().doubleValue(), period, trend));
        return lines.add(SOURCES).toString();
    }

    private boolean recent(LocalDate date) {
        LocalDate today = LocalDate.now(clock);
        return !date.isBefore(today.minusDays(7)) && !date.isAfter(today)
                && (!date.equals(today) || !LocalTime.now(clock).isBefore(LocalTime.of(15, 30)));
    }

    private List<Close> parse(byte[] page) {
        var document = Jsoup.parse(new String(page, StandardCharsets.UTF_8));
        var section = document.selectFirst("section#vk[data-name=VKOSPI][data-asof]");
        var script = document.selectFirst("script#mcData[type=application/json]");
        if (section == null || script == null) throw new MarketCache.MissingQuote();
        JsonNode chart;
        try {
            chart = JSON.readTree(script.data()).path("vk");
        } catch (JsonProcessingException invalid) {
            throw new MarketCache.MissingQuote();
        }
        var dates = chart.path("labels");
        var series = chart.path("datasets").path(0);
        var values = series.path("data");
        if (!"d".equals(chart.path("freq").asText()) || !VKOSPI.symbol.equals(series.path("label").asText())
                || !dates.isArray() || dates.isEmpty() || !values.isArray() || dates.size() != values.size()
                || !section.attr("data-asof").equals(dates.path(dates.size() - 1).asText())) {
            throw new MarketCache.MissingQuote();
        }
        var result = new ArrayList<Close>();
        for (int i = dates.size() - 1; i >= 0 && result.size() < 31; i--) {
            var price = values.path(i);
            if (!price.isNumber() || !Double.isFinite(price.doubleValue()) || price.doubleValue() <= 0) break;
            LocalDate date;
            try {
                date = LocalDate.parse(dates.path(i).asText());
            } catch (java.time.format.DateTimeParseException invalid) {
                break;
            }
            if (date.getDayOfWeek().getValue() > 5 || (!result.isEmpty() && !date.isBefore(result.getLast().date()))) break;
            result.add(new Close(date, price.decimalValue()));
        }
        if (result.isEmpty() || !recent(result.getFirst().date())) throw new MarketCache.MissingQuote();
        return List.copyOf(result);
    }

    private List<LocalDate> tradingDays(JsonNode rows) {
        if (!rows.isArray() || rows.isEmpty()) throw new MarketCache.MissingQuote();
        var dates = new ArrayList<LocalDate>();
        for (var row : rows) {
            var date = MarketIndex.KOSPI.tradingDay(row);
            if (date.getDayOfWeek().getValue() > 5 || date.isAfter(LocalDate.now(clock))
                    || (!dates.isEmpty() && !date.isBefore(dates.getLast()))) throw new MarketCache.MissingQuote();
            dates.add(date);
        }
        return List.copyOf(dates);
    }
}
