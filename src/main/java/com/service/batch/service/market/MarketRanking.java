package com.service.batch.service.market;

import com.fasterxml.jackson.databind.JsonNode;
import com.service.batch.service.ReportCache;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static com.service.batch.service.market.MarketText.*;

final class MarketRanking {
    private static final Set<String> EQUITIES = Set.of("ORD", "ADR", "PREF", "PRF", "PFD", "DEPOSITSHS");
    private final ReportCache<Boolean> classes = new ReportCache<>(512, Duration.ofHours(6));

    private record Candidate(String code, String name, OffsetDateTime traded, BigDecimal ratio, JsonNode row) {}

    String render(MarketClient client, boolean kospi, boolean up, String label) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2600);
        JsonNode rows = client.ranking(kospi, up);
        if (rows == null || !rows.isArray() || rows.isEmpty()) throw new IllegalStateException("No ranking");
        var latestAllowed = java.time.Instant.now().plus(Duration.ofMinutes(5));
        Map<String, Candidate> symbols = new HashMap<>();
        for (JsonNode row : rows) {
            String code = row.path(kospi ? "itemCode" : "symbolCode").asText("");
            String name = row.path("stockName").asText("");
            if (code.isBlank() || name.isBlank()) continue;
            try {
                OffsetDateTime traded = OffsetDateTime.parse(row.path("localTradedAt").asText());
                if (traded.toInstant().isAfter(latestAllowed)) continue;
                price(row);
                var candidate = new Candidate(code, name, traded, number(row, "fluctuationsRatio"), row);
                symbols.merge(code, candidate, (a, b) -> a.traded.isAfter(b.traded) ? a : b);
            } catch (IllegalArgumentException | DateTimeParseException ignored) {
                // One malformed quote must not invalidate the rest of the list.
            }
        }
        LocalDate latest = symbols.values().stream().map(c -> c.traded.toLocalDate()).max(LocalDate::compareTo).orElseThrow();
        Comparator<Candidate> order = Comparator.comparing(Candidate::ratio);
        var sorted = symbols.values().stream().filter(c -> c.traded.toLocalDate().equals(latest))
                .filter(c -> c.ratio.signum() == (up ? 1 : -1))
                .sorted((up ? order.reversed() : order).thenComparing(Candidate::code)).toList();
        List<Candidate> selected;
        try {
            selected = kospi ? sorted.stream().limit(5).toList() : equities(client, sorted, deadline);
        } catch (Unconfirmed ex) {
            return label + " 순위 보류 · 상위 후보 분류 확인 불가";
        }
        if (selected.isEmpty()) return label + " " + UNAVAILABLE;
        var newest = selected.stream().max(Comparator.comparing(Candidate::traded)).orElseThrow();
        var out = new StringBuilder("**" + label + "** · " + time(newest.row) + " · " + selected.size() + "종목");
        int rank = 0;
        for (Candidate c : selected) {
            out.append("\n").append(++rank).append(". ").append(c.name).append(" (").append(c.code)
                    .append(") ").append(change(c.row)).append(" · ").append(money(price(c.row), kospi ? "원" : "달러"));
        }
        return out.toString();
    }

    private static final class Unconfirmed extends RuntimeException {}

    // Never skip an unclassified candidate ahead of the cut. At most two batches per direction.
    private List<Candidate> equities(MarketClient client, List<Candidate> sorted, long deadline) {
        List<Candidate> result = new ArrayList<>();
        int limit = Math.min(10, sorted.size());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < limit && result.size() < 5; i += 5) {
                var batch = sorted.subList(i, Math.min(i + 5, limit));
                var checks = batch.stream().<Callable<Boolean>>map(candidate -> () -> eligible(client, candidate)).toList();
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new Unconfirmed();
                var futures = executor.invokeAll(checks, remaining, TimeUnit.NANOSECONDS);
                for (int j = 0; j < batch.size() && result.size() < 5; j++) {
                    if (futures.get(j).get()) result.add(batch.get(j));
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new Unconfirmed();
        } catch (ExecutionException | CancellationException ex) {
            throw new Unconfirmed();
        }
        return result;
    }

    private boolean eligible(MarketClient client, Candidate candidate) {
        String symbol = candidate.row.path("reutersCode").asText("");
        if (!symbol.matches("[A-Za-z0-9.-]{1,24}")) throw new Unconfirmed();
        return classes.get(symbol, () -> {
            var quote = client.quote(symbol, false);
            String type = quote.path("stockCodeClassificationType").asText("");
            if (!symbol.equals(quote.path("reutersCode").asText())) throw new Unconfirmed();
            if (quote.path("isEtf").asBoolean() || Set.of("RTS", "UNT", "WRT", "WAR", "WARRANT", "ETFE", "ETF", "ETN").contains(type)) {
                return false;
            }
            if (!EQUITIES.contains(type)) throw new Unconfirmed();
            return true;
        });
    }
}
