package com.service.batch.service.market;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class IndexTrend {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM/dd");
    private static final String BARS = "▁▂▃▄▅▆▇█";
    private final List<Day> days = new ArrayList<>();
    private final double current;

    private record Day(LocalDate date, double price, double previous) {}

    // Adjacent quotes are rounded independently to two decimal places.
    private static final BigDecimal ROUNDING = new BigDecimal("0.01");

    IndexTrend(MarketIndex index, LocalDate date, double current, JsonNode... pages) {
        this.current = current;
        LocalDate last = null;
        BigDecimal expectedClose = null;
        for (JsonNode page : pages) {
            if (page == null || !page.isArray()) return;
            for (JsonNode row : page) {
                try {
                    LocalDate day = index.tradingDay(row);
                    if (last == null ? !date.equals(day) : !day.isBefore(last)) return;
                    var close = MarketText.price(row);
                    if (expectedClose != null && expectedClose.subtract(close).abs().compareTo(ROUNDING) > 0) return;
                    var previous = close.subtract(MarketText.number(row, "compareToPreviousClosePrice"));
                    if (previous.signum() <= 0) return;
                    days.add(new Day(day, last == null ? current : close.doubleValue(), previous.doubleValue()));
                    expectedClose = previous;
                    last = day;
                } catch (java.time.DateTimeException | IllegalArgumentException invalid) {
                    // A broken older row must not invalidate the shorter windows already checked.
                    return;
                }
            }
        }
    }

    static String percent(double end, double start) {
        return String.format(Locale.US, "%+.2f%%", (end - start) * 100 / start);
    }

    String change(int n) {
        return days.size() < n ? "확인 불가" : percent(current, days.get(n - 1).previous);
    }

    String chart(int n, boolean details) {
        if (days.size() < n) return n + "거래일 추세 확인 불가";
        List<Day> window = days.subList(0, n);
        double min = window.stream().mapToDouble(Day::price).min().orElseThrow();
        double max = window.stream().mapToDouble(Day::price).max().orElseThrow();
        StringBuilder bars = new StringBuilder();
        int up = 0, down = 0;
        for (int i = n - 1; i >= 0; i--) {
            Day d = window.get(i);
            int level = max == min ? 3 : (int) Math.round(7 * (d.price - min) / (max - min));
            bars.append(BARS.charAt(level));
            if (d.price > d.previous + 0.001) up++;
            if (d.price < d.previous - 0.001) down++;
        }
        String chart = n + "거래일 " + DATE.format(window.getLast().date) + " `" + bars + "` "
                + DATE.format(window.getFirst().date) + " (" + change(n) + ")";
        if (!details) return chart;
        String summary = String.format(Locale.US,
                "\n종가 범위(최근값 포함) %,.2f ~ %,.2f · 상승 %d일 / 하락 %d일 / 보합 %d일",
                min, max, up, down, n - up - down);
        return chart + summary;
    }
}
