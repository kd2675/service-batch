package com.service.batch.service.kospi;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class KospiTrend {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM/dd");
    private static final String BARS = "▁▂▃▄▅▆▇█";
    private final List<Day> days = new ArrayList<>();
    private final double current;

    private record Day(LocalDate date, double price, double previous) {}

    KospiTrend(LocalDate date, double current, JsonNode... pages) {
        this.current = current;
        LocalDate last = null;
        for (JsonNode page : pages) {
            if (page == null || !page.isArray()) return;
            for (JsonNode row : page) {
                LocalDate tradingDay = LocalDate.parse(row.path("localTradedAt").asText());
                if (last == null ? !date.equals(tradingDay) : !tradingDay.isBefore(last)) return;
                double close = number(row, "closePrice");
                double previous = close - number(row, "compareToPreviousClosePrice");
                // Stop at a missing session or a shifted page instead of counting it as one trading day.
                if (close <= 0 || previous <= 0 || (last != null && Math.abs(days.getLast().previous - close) > 0.01)) return;
                days.add(new Day(tradingDay, last == null ? current : close, previous));
                last = tradingDay;
            }
        }
    }

    static double number(JsonNode node, String field) {
        double value = Double.parseDouble(node.path(field).asText().replace(",", ""));
        if (!Double.isFinite(value)) throw new IllegalArgumentException(field);
        return value;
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
