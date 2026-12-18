package com.service.batch.service.market.flow;

import com.service.batch.utils.MattermostTable;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.service.batch.utils.MattermostTable.Column.left;
import static com.service.batch.utils.MattermostTable.Column.right;

final class FlowPerformance {
    private static final int[] HORIZONS = {1, 5, 20};

    private FlowPerformance() {}

    static String render(FlowStore store, List<FlowStore.Day> days, int requested, boolean strength) {
        String heading = "**개미지표 · " + (strength ? "거래대금 대비 개인 순매수 비율" : "개인 순매수대금")
                + " 상위 10종목**\n코스피 · KRX · 한투 가격 기준 " + days.getFirst().date();
        int horizon = days.size() > 20 ? 20 : days.size() > 5 ? 5 : 1;
        if (days.size() <= horizon) return heading + "\n선정 이후 첫 거래일의 가격을 기다리고 있습니다.";

        // Walk backwards by selection date, stopping only after the requested number of complete cohorts.
        var stats = new Stats();
        int scanned = 0;
        int latest = days.getFirst().number();
        int oldest = days.getLast().number();
        int last = latest - horizon;
        while (last >= oldest && stats.valid < requested) {
            int page = Math.min(64, Math.max(8, requested - stats.valid));
            int first = Math.max(oldest, last - page + 1);
            var cohorts = load(store, first, last, horizon, strength);
            for (int day = last; day >= first && stats.valid < requested; day--) {
                scanned++;
                var stocks = cohorts.get(day);
                if (stocks == null) continue;
                // A missing constituent invalidates this date for all horizons, including the benchmark.
                if (stocks.values().stream().anyMatch(series -> Arrays.stream(series).anyMatch(r -> r <= 0)))
                    continue;
                stats.add(stocks, days, latest - day, horizon);
            }
            last = first - 1;
        }

        int valid = stats.valid;
        if (valid == 0) return heading + "\n선정 종목 또는 이후 가격 자료가 부족합니다. 미평가 " + scanned + "일";
        heading += "\n선정일 " + stats.oldest + " ~ " + stats.newest
                + " · 요청 " + requested + "일 중 " + valid + "일 평가";
        var table = new MattermostTable(left("거래일 후"), right("평균 등락"), right("코스피 대비"), right("지수 상회일"));
        for (int h = 0; h < HORIZONS.length; h++) {
            if (HORIZONS[h] > horizon) {
                table.row(HORIZONS[h] + "일", "집계 중", "-", "-");
            } else {
                table.row(HORIZONS[h] + "일", String.format(Locale.US, "%+.2f%%", stats.returns[h] * 100 / valid),
                        String.format(Locale.US, "%+.2f%%p", stats.excess[h] * 100 / valid), stats.wins[h] + "/" + valid);
            }
        }
        return table.render(heading, "편입 " + stats.count + "회 · 고유 " + stats.codes.size() + "종목 · 미평가 " + (scanned - valid)
                + "일\n선정일 종가부터 동일 비중 · 배당 및 거래비용 제외");
    }

    private static Map<Integer, Map<String, double[]>> load(FlowStore store, int first, int last,
                                                          int horizon, boolean strength) {
        Map<Integer, Map<String, double[]>> cohorts = new HashMap<>();
        store.observations(first, last, strength, row -> {
            double[] ratios = cohorts.computeIfAbsent(row.selection(), ignored -> new HashMap<>())
                    .computeIfAbsent(row.code(), ignored -> new double[horizon]);
            int offset = row.session() - row.selection();
            if (offset >= 1 && offset <= horizon && row.ratio() != null) ratios[offset - 1] = row.ratio();
        });
        return cohorts;
    }

    private static final class Stats {
        int valid;
        int count;
        LocalDate newest;
        LocalDate oldest;
        final HashSet<String> codes = new HashSet<>();
        final double[] returns = new double[HORIZONS.length];
        final double[] excess = new double[HORIZONS.length];
        final int[] wins = new int[HORIZONS.length];

        void add(Map<String, double[]> stocks, List<FlowStore.Day> days, int start, int horizon) {
            oldest = days.get(start).date();
            if (valid == 0) newest = oldest;
            valid++;
            count += stocks.size();
            codes.addAll(stocks.keySet());
            for (int h = 0; h < HORIZONS.length && HORIZONS[h] <= horizon; h++) {
                int n = HORIZONS[h];
                double sum = 0;
                for (double[] series : stocks.values()) {
                    double factor = 1;
                    for (int i = 0; i < n; i++) factor *= series[i];
                    sum += factor - 1;
                }
                double portfolio = sum / stocks.size();
                double benchmark = days.get(start - n).index() / days.get(start).index() - 1;
                returns[h] += portfolio;
                excess[h] += portfolio - benchmark;
                if (portfolio - benchmark > 1e-10) wins[h]++;
            }
        }
    }
}
