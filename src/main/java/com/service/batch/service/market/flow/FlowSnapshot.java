package com.service.batch.service.market.flow;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Complete KRX session, KRW amounts. priceRatio = adjusted close / previous adjusted close. */
record FlowSnapshot(LocalDate tradeDay, LocalDate previousDay, String market, String exchange,
                    String source, int revision, boolean finalized, int expectedCount,
                    BigDecimal indexClose, List<Stock> stocks) {
    record Stock(String code, String name, BigDecimal priceRatio, long turnover, long retail,
                 long foreignNet, long institution, long pension, long privateFund) {
        void validate() {
            validateIdentity(code, name);
            if (turnover < 0 || (priceRatio != null && (priceRatio.signum() <= 0
                    || priceRatio.scale() > 12 || priceRatio.compareTo(BigDecimal.valueOf(100000000)) >= 0))) {
                throw new IllegalArgumentException("Invalid stock or adjustment");
            }
            for (long amount : new long[]{retail, foreignNet, institution, pension, privateFund}) {
                if (amount < -turnover || amount > turnover) throw new IllegalArgumentException("Invalid flow unit");
            }
        }
    }

    static void validateIdentity(String code, String name) {
        if (!code.matches("[A-Z0-9]{6}") || name.isBlank() || name.length() > 100
                || name.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Invalid stock code or name");
    }

    void validate(LocalDate today) {
        if (!"KOSPI".equals(market) || !"KRX".equals(exchange) || !finalized || revision < 1
                || !source.matches("[A-Za-z0-9_-]{1,48}") || tradeDay.isAfter(today)
                || !previousDay.isBefore(tradeDay) || indexClose.signum() <= 0 || indexClose.scale() > 6
                || stocks.isEmpty() || expectedCount != stocks.size() || expectedCount > 10000) {
            throw new IllegalArgumentException("Invalid session or incomplete coverage");
        }
        var codes = new HashSet<String>();
        for (var stock : stocks) {
            if (stock == null || !codes.add(stock.code())) throw new IllegalArgumentException("Invalid or duplicate row");
            stock.validate();
        }
    }

    Map<String, Integer> topRetail(boolean strength) {
        var ordered = stocks.stream().filter(s -> s.retail > 0).sorted((a, b) -> {
            int order = strength
                    ? BigDecimal.valueOf(b.retail).multiply(BigDecimal.valueOf(a.turnover))
                        .compareTo(BigDecimal.valueOf(a.retail).multiply(BigDecimal.valueOf(b.turnover)))
                    : Long.compare(b.retail, a.retail);
            return order == 0 ? a.code.compareTo(b.code) : order;
        }).limit(10).toList();
        Map<String, Integer> ranks = new HashMap<>();
        for (var stock : ordered) ranks.put(stock.code, ranks.size() + 1);
        return ranks;
    }

    static String key(String input) {
        return Normalizer.normalize(input, Normalizer.Form.NFKC).replaceAll("(?U)\\s+", "").toUpperCase(Locale.ROOT);
    }
}
