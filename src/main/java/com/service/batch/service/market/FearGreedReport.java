package com.service.batch.service.market;

import com.service.batch.service.ReportCache;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

import static com.service.batch.service.market.MarketIndex.US_SENTIMENT;

final class FearGreedReport {
    private record Point(LocalDate date, double score) {
        String day() { return date.format(DAY); }
    }
    private record Series(List<Point> points, String rating) {}
    private static final String WIDTHS = " ▏▎▍▌▋▊▉";
    private static final String HEIGHTS = " ▁▂▃▄▅▆▇█";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MM/dd");
    private final ReportCache<Series> cache = new ReportCache<>(2, Duration.ofMinutes(15));
    private final Clock clock;

    FearGreedReport(Clock clock) {
        this.clock = clock;
    }

    String render(MarketClient client, MarketIndex index, String period) {
        if (!List.of("", "5", "30").contains(period)) {
            String command = "$" + index.keyword;
            return "사용법 `" + command + "`, `" + command + " 5`, `" + command + " 30`";
        }
        var data = IndexReport.fetch(index.label, () -> cache.get(index.symbol, () -> {
            byte[] body = client.fearGreed(index);
            Series series = index == US_SENTIMENT ? american(body) : korean(body);
            if (!recent(index, series)) throw new MarketCache.MissingQuote();
            return series;
        })).join();
        String source = index == US_SENTIMENT
                ? "[CNN](https://www.cnn.com/markets/fear-and-greed) · [일별 자료](" + index.source + ")"
                : "[Macro Dashboard · 한국판 자체 산출](" + index.source + ")";
        if (data == null || !recent(index, data)) {
            return index.label + " 최근 7일 이내 자료 확인 불가\n" + source;
        }

        var points = data.points();
        var latest = points.getFirst();
        var lines = new StringJoiner("\n");
        lines.add(format("**%s · %.1f/100 · %s**", index.label, latest.score(), data.rating()));
        lines.add(latest.date() + (index == US_SENTIMENT ? " 뉴욕" : " 한국") + " 기준 · 일별 자료");
        var expected = LocalDate.now(clock.withZone(index.zone)).minusDays(1);
        while (expected.getDayOfWeek().getValue() > 5) expected = expected.minusDays(1);
        if (latest.date().isBefore(expected)) lines.add("⚠ 직전 평일보다 오래된 자료입니다. 휴장 또는 발표 지연 가능성이 있습니다.");
        if (points.size() > 1) {
            var prior = points.get(1);
            double move = delta(latest, prior);
            lines.add("").add(format("%s %.1f점 → %s %.1f점 · **%s**",
                    prior.day(), prior.score(), latest.day(), latest.score(), change(move)));
            lines.add(explain(move, data.rating()));
        }

        int count = "30".equals(period) ? 30 : 5;
        var window = points.subList(0, Math.min(count, points.size())).reversed();
        if (window.size() < count) {
            lines.add("").add("최근 " + count + "회 추이 확인 불가 · 확보한 자료 " + window.size() + "회");
        }
        if (window.size() > 1) lines.add("").add(trend(window));
        lines.add("").add("**읽는 법** · 0은 극단적 공포, 50은 중립, 100은 극단적 탐욕입니다.");
        lines.add(index == US_SENTIMENT
                ? "미국 주가 흐름, 옵션 거래, 안전자산 수요 등 7개 지표로 투자 심리를 측정합니다."
                : "코스피 흐름, 신용융자, 변동성 등 국내 지표 7개를 같은 비중으로 반영합니다.");
        return lines.add("점수는 주가 상승 확률을 뜻하지 않습니다.").add("").add(source).toString();
    }

    private static String trend(List<Point> window) {
        var first = window.getFirst();
        var latest = window.getLast();
        var order = Comparator.comparingDouble(Point::score);
        var low = window.stream().min(order).orElseThrow();
        var high = window.stream().max(order).orElseThrow();
        double mean = window.stream().mapToDouble(Point::score).average().orElseThrow();
        boolean shortWindow = window.size() <= 5;
        var lines = new StringJoiner("\n");
        lines.add(format("**최근 %d회** · %s~%s · 첫날 대비 %s", window.size(),
                first.day(), latest.day(), change(delta(latest, first))));
        lines.add(shortWindow ? "날짜 · 점수 · 막대 한 칸은 5점" : "왼쪽부터 날짜순 · 세로 한 칸은 10점");
        lines.add("").add("```").add(shortWindow ? dailyBars(window) : history(window, high.score())).add("```").add("");
        if (low.score() == high.score()) return lines.add(format("기간 내내 %.1f점으로 같았습니다.", mean)).toString();
        return lines.add(format("평균 %.1f점 · 최저 %.1f점 (%s) · 최고 %.1f점 (%s)",
                mean, low.score(), low.day(), high.score(), high.day())).toString();
    }

    // Compare the same one-decimal scores that readers see on either side of the arrow.
    private static double delta(Point latest, Point previous) {
        return (Math.round(latest.score() * 10) - Math.round(previous.score() * 10)) / 10.0;
    }

    private static String change(double delta) {
        return delta == 0 ? "변동 없음" : format("%+.1f점", delta);
    }

    private static String explain(double delta, String rating) {
        if (delta == 0) return "직전과 같은 수준으로, 현재 " + rating + " 구간입니다.";
        if (rating.endsWith("공포")) {
            return delta > 0 ? "투자 심리가 개선됐지만 여전히 " + rating + " 구간입니다." : "투자 심리가 더 위축됐습니다.";
        }
        if (rating.endsWith("탐욕")) {
            return delta > 0 ? "위험자산 선호가 강해졌습니다." : "열기가 식었지만 여전히 " + rating + " 구간입니다.";
        }
        return "점수가 " + (delta > 0 ? "올랐으며" : "내렸으며") + " 현재 중립 구간입니다.";
    }

    // One full block represents five points. At 100 the longest row is 33 characters.
    private static String dailyBars(List<Point> window) {
        var result = new StringJoiner("\n");
        for (var point : window) {
            int eighths = (int) Math.round(point.score() * 8 / 5);
            var bar = "█".repeat(eighths / 8);
            if (eighths % 8 != 0) bar += WIDTHS.charAt(eighths % 8);
            result.add(format("%s %5.1f │%s", point.day(), point.score(), bar));
        }
        return result.toString();
    }

    // One column per observation. Keep the baseline at zero and omit empty rows above the peak.
    private static String history(List<Point> window, double peak) {
        var result = new StringJoiner("\n");
        for (int row = Math.max(1, (int) Math.ceil(peak / 10)); row > 0; row--) {
            var line = new StringBuilder(format("%3d│", row * 10));
            for (var point : window) {
                int eighths = (int) Math.round(point.score() * 8 / 10);
                line.append(HEIGHTS.charAt(Math.clamp(eighths - (row - 1) * 8, 0, 8)));
            }
            result.add(line.toString().stripTrailing());
        }
        result.add("  0└" + "─".repeat(window.size()));
        if (window.size() >= 12) {
            var axis = new StringBuilder(" ".repeat(window.size()));
            axis.replace(0, 5, window.getFirst().day());
            axis.replace(window.size() - 5, window.size(), window.getLast().day());
            if (window.size() >= 20) {
                int mid = window.size() / 2;
                axis.replace(mid - 2, mid + 3, window.get(mid).day());
            }
            result.add("    " + axis);
        }
        return result.toString();
    }

    private static String format(String pattern, Object... args) {
        return String.format(Locale.US, pattern, args);
    }

    private boolean recent(MarketIndex index, Series data) {
        var today = LocalDate.now(clock.withZone(index.zone));
        var date = data.points().getFirst().date();
        return !date.isAfter(today) && !date.isBefore(today.minusDays(7));
    }

    private static void append(List<Point> points, String date, double score) {
        var day = LocalDate.parse(date);
        if (day.getDayOfWeek().getValue() > 5 || (!points.isEmpty() && !day.isBefore(points.getLast().date()))
                || !Double.isFinite(score) || score < 0 || score > 100) throw new MarketCache.MissingQuote();
        points.add(new Point(day, score));
    }

    private static Series american(byte[] body) {
        var rows = new String(body, StandardCharsets.UTF_8).lines().toList();
        if (rows.size() < 2 || !"Date,Fear Greed,Rating".equals(rows.getFirst())) throw new MarketCache.MissingQuote();
        var points = new ArrayList<Point>();
        String rating = null;
        for (int i = rows.size() - 1; i > 0 && points.size() < 30; i--) {
            var fields = rows.get(i).split(",", -1);
            if (fields.length != 3) throw new MarketCache.MissingQuote();
            append(points, fields[0], Double.parseDouble(fields[1]));
            if (rating == null) rating = switch (fields[2]) {
                case "extreme fear" -> "극단적 공포";
                case "fear" -> "공포";
                case "neutral" -> "중립";
                case "greed" -> "탐욕";
                case "extreme greed" -> "극단적 탐욕";
                default -> throw new MarketCache.MissingQuote();
            };
        }
        return new Series(List.copyOf(points), rating);
    }

    private static Series korean(byte[] body) {
        var chart = MacroChart.daily(body, "fg", "공포탐욕지수", "한국판 공포탐욕지수");
        var points = new ArrayList<Point>();
        for (int i = chart.dates().size() - 1; i >= 0 && points.size() < 30; i--) {
            var score = chart.values().get(i);
            if (!score.isNumber()) throw new MarketCache.MissingQuote();
            append(points, chart.dates().get(i).asText(), score.doubleValue());
        }
        var now = chart.document().selectFirst(".ix-kpi:has(span:matchesOwn(^지금$))");
        if (now == null) throw new MarketCache.MissingQuote();
        var value = now.select("b").text().split(" · ", 2);
        var latest = points.getFirst();
        if (value.length != 2 || !value[0].matches("[0-9]{1,3}")
                || Math.abs(Integer.parseInt(value[0]) - latest.score()) > 0.5
                || !now.select("small").text().equals(latest.date().toString().replace('-', '.'))
                || !List.of("극단적 공포", "공포", "중립", "탐욕", "극단적 탐욕").contains(value[1])) {
            throw new MarketCache.MissingQuote();
        }
        return new Series(List.copyOf(points), value[1]);
    }
}
