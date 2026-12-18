package com.service.batch.service.market.flow;

import com.service.batch.service.market.flow.FlowReport.Investor;
import com.service.batch.service.market.flow.FlowSnapshot.Stock;
import com.service.batch.service.market.flow.FlowStore.Day;
import com.service.batch.utils.MattermostTable;

import java.math.BigInteger;
import java.util.*;
import java.util.stream.Collectors;

import static com.service.batch.service.market.flow.FlowReport.*;
import static com.service.batch.utils.MattermostTable.Column.left;
import static com.service.batch.utils.MattermostTable.Column.right;

final class FlowSignals {
    private record Key(Stock stock, Investor investor) {}
    private record Streak(Key key, int length, BigInteger total) {}
    private record Signal(Key key, double score) {}

    private FlowSignals() {}

    static String streaks(FlowStore store, List<Day> days) {
        Day day = days.getFirst();
        String heading = title("5거래일 이상 연속 순매수", day);
        if (days.size() < 5) return heading + "\n최소 5거래일이 필요합니다. 현재 " + days.size() + "일";
        Map<Key, BigInteger> running = new HashMap<>();
        List<Streak> result = new ArrayList<>();
        for (int offset = 0; offset < days.size(); offset += 21) {
            int last = day.number() - offset;
            var block = store.entries(last - 20, last).stream().collect(Collectors.groupingBy(FlowStore.Entry::session,
                    Collectors.toMap(row -> row.stock().code(), FlowStore.Entry::stock)));
            for (int step = 0; step < 21 && offset + step < days.size(); step++) {
                var stocks = block.get(last - step);
                int length = offset + step;
                if (length == 0) {
                    stocks.values().forEach(stock -> {
                        for (var investor : Investor.values()) if (investor.net(stock) > 0)
                            running.put(new Key(stock, investor), BigInteger.valueOf(investor.net(stock)));
                    });
                    continue;
                }
                var iterator = running.entrySet().iterator();
                while (iterator.hasNext()) {
                    var item = iterator.next();
                    var key = item.getKey();
                    var prior = stocks.get(key.stock.code());
                    if (prior == null || key.investor.net(prior) <= 0) {
                        if (length >= 5) result.add(new Streak(key, length, item.getValue()));
                        iterator.remove();
                    } else {
                        item.setValue(item.getValue().add(BigInteger.valueOf(key.investor.net(prior))));
                    }
                }
                if (running.isEmpty()) break;
            }
            if (running.isEmpty()) break;
        }
        running.forEach((key, total) -> result.add(new Streak(key, days.size(), total)));
        if (result.isEmpty()) return heading + "\n조건에 맞는 종목이 없습니다.";
        var table = new MattermostTable(left("종목"), left("주체"), right("거래일"), right("누적"));
        result.stream().sorted(Comparator.comparingInt(Streak::length).thenComparing(Streak::total).reversed()
                .thenComparing(s -> s.key.stock.code()).thenComparing(s -> s.key.investor)).limit(10)
                .forEach(s -> table.row(s.key.stock.name(), s.key.investor.label,
                        s.length + (s.length == days.size() ? "+" : ""), amount(s.total)));
        return table.render(heading, "연속 일수순 · +는 보유 이력 전체에서 연속 순매수");
    }

    static String unusual(FlowStore store, List<Day> days, boolean selling) {
        Day day = days.getFirst();
        String heading = title(selling ? "하락 종목 중 개인 순매도 급증" : "평소보다 큰 순매수", day);
        if (days.size() < 21) return heading + "\n최소 21거래일이 필요합니다. 현재 " + days.size() + "일";
        var histories = store.entries(day.number() - 20, day.number()).stream()
                .map(FlowStore.Entry::stock).collect(Collectors.groupingBy(Stock::code));
        List<Signal> result = new ArrayList<>();
        int measured = 0;
        for (var stocks : histories.values()) {
            if (stocks.size() != 21 || stocks.stream().anyMatch(s -> s.turnover() == 0)) continue;
            Stock current = stocks.getFirst();
            if (selling && current.priceRatio() == null) continue;
            for (var investor : Investor.values()) {
                if (selling && investor != Investor.RETAIL) continue;
                double score = zScore(stocks, investor);
                if (!Double.isFinite(score)) continue;
                measured++;
                if (selling ? current.priceRatio().doubleValue() < 1 && current.retail() < 0 && score <= -2
                        : investor.net(current) > 0 && score >= 2) {
                    result.add(new Signal(new Key(current, investor), score));
                }
            }
        }
        if (measured == 0) return heading + "\n직전 20일 거래대금이나 수급 변동 이력이 부족합니다.";
        if (result.isEmpty()) return heading + "\n조건에 맞는 종목이 없습니다.";
        var table = new MattermostTable(left("종목"), left("주체"), right("등락률"), right("순매수"), right("표준점수"));
        result.stream().sorted(Comparator.comparingDouble((Signal s) -> Math.abs(s.score)).reversed()
                .thenComparing(s -> s.key.stock.code()).thenComparing(s -> s.key.investor)).limit(10)
                .forEach(s -> table.row(s.key.stock.name(), s.key.investor.label, change(s.key.stock),
                        amount(s.key.investor.net(s.key.stock)), String.format(Locale.US, "%+.2f", s.score)));
        return table.render(heading, "거래대금 대비 순매수 비율 · 직전 20일 평균에서 " + (selling ? "−2σ 이하" : "+2σ 이상"));
    }

    // Newest first. Exclude the observation under test from the reference distribution.
    static double zScore(List<Stock> stocks, Investor investor) {
        double mean = 0, m2 = 0;
        for (int i = 1; i <= 20; i++) {
            Stock prior = stocks.get(i);
            double x = (double) investor.net(prior) / prior.turnover();
            double delta = x - mean;
            mean += delta / i;
            m2 += delta * (x - mean);
        }
        if (m2 <= 0) return Double.NaN;
        Stock now = stocks.getFirst();
        return ((double) investor.net(now) / now.turnover() - mean) / Math.sqrt(m2 / 20);
    }
}
