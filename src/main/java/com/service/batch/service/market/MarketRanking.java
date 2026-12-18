package com.service.batch.service.market;

import com.fasterxml.jackson.databind.JsonNode;
import com.service.batch.service.ReportCache;
import com.service.batch.utils.MattermostTable;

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
import java.util.stream.Stream;

import static com.service.batch.service.market.MarketText.*;

final class MarketRanking {
    private static final Set<String> EQUITIES = Set.of("ORD", "ADR", "PREF", "PRF", "PFD", "DEPOSITSHS");
    private static final int LIMIT = 10;
    private static final int MAX_PAGES = 5;
    private static final BigDecimal MIN_WON = BigDecimal.valueOf(10_000_000_000L);
    private final ReportCache<Boolean> classes = new ReportCache<>(512, Duration.ofHours(6));
    private final ReportCache<String> nasdaq = new ReportCache<>(2, Duration.ofSeconds(20));
    private final ReportCache<Board> boards = new ReportCache<>(4, Duration.ofSeconds(20));

    enum Market {
        KOSPI("코스피", 100), KOSDAQ("코스닥", 100), NASDAQ("나스닥", 50);

        final String label;
        final int pageSize;

        Market(String label, int pageSize) {
            this.label = label;
            this.pageSize = pageSize;
        }
    }

    private record Candidate(Market market, String code, String name, OffsetDateTime traded, BigDecimal ratio,
                             JsonNode row) {
        boolean largeMove() {
            return ratio.abs().compareTo(BigDecimal.TEN) >= 0;
        }

        boolean stock() {
            return market == Market.NASDAQ || ("stock".equalsIgnoreCase(row.path("stockEndType").asText())
                    && !name.contains("스팩") && !name.contains("기업인수목적"));
        }

        BigDecimal turnover() {
            // Domestic raw values are won. The formatted field uses millions of won.
            return row.hasNonNull("accumulatedTradingValueRaw")
                    ? number(row, "accumulatedTradingValueRaw") : number(row, "accumulatedTradingValue").movePointRight(6);
        }
    }

    private record Board(Candidate newest, List<Candidate> stocks, boolean truncated) {}

    private Board board(MarketClient client, Market market, boolean up) {
        if (market == Market.NASDAQ) return load(client, market, up);
        return boards.get(market.name() + up, () -> load(client, market, up));
    }

    private Board load(MarketClient client, Market market, boolean up) {
        Map<String, Candidate> symbols = new HashMap<>();
        for (int page = 1; ; page++) {
            JsonNode rows = client.ranking(market, up, page);
            if (rows == null || !rows.isArray() || (page == 1 && rows.isEmpty())) throw new MarketCache.MissingQuote();
            var latestAllowed = java.time.Instant.now().plus(Duration.ofMinutes(5));
            boolean nearCutoff = false;
            for (int i = 0; i < rows.size(); i++) {
                JsonNode row = rows.get(i);
                String code = row.path(market == Market.NASDAQ ? "symbolCode" : "itemCode").asText("");
                String name = row.path("stockName").asText("");
                if (code.isBlank() || name.isBlank()) continue;
                try {
                    OffsetDateTime traded = OffsetDateTime.parse(row.path("localTradedAt").asText());
                    if (traded.toInstant().isAfter(latestAllowed)) continue;
                    price(row);
                    var candidate = new Candidate(market, code, name, traded, number(row, "fluctuationsRatio"), row);
                    symbols.merge(code, candidate, (a, b) -> a.traded.isAfter(b.traded) ? a : b);
                    // Quotes may move between the provider sorting the page and returning the prices.
                    if (i >= rows.size() - LIMIT && candidate.largeMove()) nearCutoff = true;
                } catch (IllegalArgumentException | DateTimeParseException ignored) {
                    // One malformed quote must not invalidate the rest of the list.
                }
            }
            var newest = symbols.values().stream().max(Comparator.comparing(Candidate::traded)).orElseThrow();
            LocalDate latest = newest.traded.toLocalDate();
            Comparator<Candidate> order = Comparator.comparing(Candidate::ratio);
            var sorted = symbols.values().stream().filter(c -> c.traded.toLocalDate().equals(latest))
                    .filter(c -> c.ratio.signum() == (up ? 1 : -1)).filter(Candidate::stock)
                    .sorted((up ? order.reversed() : order).thenComparing(Candidate::code)).toList();
            if (market != Market.NASDAQ && symbols.values().stream().noneMatch(c -> c.row.hasNonNull("stockEndType"))) {
                throw new MarketCache.MissingQuote();
            }
            boolean more = market != Market.NASDAQ && rows.size() == market.pageSize
                    && (nearCutoff || sorted.size() < LIMIT);
            if (!more || page == MAX_PAGES) return new Board(newest, sorted, more);
        }
    }

    String domestic(MarketClient client, boolean up) {
        String label = up ? "국내 상승" : "국내 하락";
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var kospi = executor.submit(() -> board(client, Market.KOSPI, up));
            var kosdaq = executor.submit(() -> board(client, Market.KOSDAQ, up));
            return byTurnover(label, kospi.get(), kosdaq.get());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new MarketCache.MissingQuote();
        } catch (ExecutionException ex) {
            throw new MarketCache.MissingQuote();
        }
    }

    private record Active(Candidate stock, BigDecimal won) {}

    private String byTurnover(String label, Board kospi, Board kosdaq) {
        if (!kospi.newest.traded.toLocalDate().equals(kosdaq.newest.traded.toLocalDate())) {
            return label + " 순위 보류 · 코스피·코스닥 거래일 불일치";
        }
        var newest = kospi.newest.traded.isAfter(kosdaq.newest.traded) ? kospi.newest : kosdaq.newest;
        var active = new ArrayList<Active>();
        int missing = 0;
        for (var stock : Stream.concat(kospi.stocks.stream(), kosdaq.stocks.stream()).filter(Candidate::largeMove).toList()) {
            try {
                BigDecimal won = stock.turnover();
                if (won.signum() < 0) missing++;
                else if (won.compareTo(MIN_WON) >= 0) active.add(new Active(stock, won));
            } catch (NumberFormatException invalid) {
                missing++;
            }
        }
        active.sort(Comparator.comparing(Active::won).reversed().thenComparing(a -> a.stock.code));
        var out = new StringBuilder("**" + label + "** · " + time(newest.row));
        if (kospi.truncated || kosdaq.truncated) out.append(" · 일부 집계(시장별 최대 500개)");
        if (missing > 0) out.append(" · 거래대금 미확인 ").append(missing).append("종목 제외");
        if (active.isEmpty()) {
            return out.append(missing > 0 || kospi.truncated || kosdaq.truncated
                    ? " · 확인된 조건 충족 종목 없음" : " · 조건 충족 종목 없음").toString();
        }
        int rank = 0;
        for (Active entry : active.subList(0, Math.min(LIMIT, active.size()))) {
            var c = entry.stock;
            out.append("\n").append(++rank).append(". ").append(MattermostTable.text(c.name))
                    .append(" (").append(c.market.label).append(" ").append(MattermostTable.text(c.code))
                    .append(") ").append(change(c.row)).append(" · ").append(money(price(c.row), "원"))
                    .append(String.format(Locale.US, " · %,.2f억원", entry.won.movePointLeft(8)));
        }
        return out.toString();
    }

    String render(MarketClient client, Market market, boolean up, String label) {
        if (market == Market.NASDAQ) return nasdaq.get(label, () -> byRatio(client, market, up, label));
        return byRatio(client, market, up, label);
    }

    private String byRatio(MarketClient client, Market market, boolean up, String label) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2600);
        Board board = board(client, market, up);
        List<Candidate> selected;
        try {
            selected = market == Market.NASDAQ ? equities(client, board.stocks, deadline)
                    : board.stocks.stream().limit(LIMIT).toList();
        } catch (Unconfirmed ex) {
            return label + " 순위 보류 · 상위 후보 분류 확인 불가";
        }
        if (selected.isEmpty()) return label + " " + UNAVAILABLE;
        var newest = selected.stream().max(Comparator.comparing(Candidate::traded)).orElseThrow();
        var out = new StringBuilder("**" + label + "** · " + time(newest.row) + " · " + selected.size() + "종목");
        if (board.truncated) out.append(" · 일부 집계(최대 500개)");
        int rank = 0;
        for (Candidate c : selected) {
            out.append("\n").append(++rank).append(". ").append(MattermostTable.text(c.name))
                    .append(" (").append(MattermostTable.text(c.code)).append(") ").append(change(c.row))
                    .append(" · ").append(money(price(c.row), market == Market.NASDAQ ? "달러" : "원"));
        }
        return out.toString();
    }

    private static final class Unconfirmed extends RuntimeException {}

    // Never skip an unclassified candidate ahead of the cut. At most four batches per direction.
    private List<Candidate> equities(MarketClient client, List<Candidate> sorted, long deadline) {
        List<Candidate> result = new ArrayList<>();
        int limit = Math.min(20, sorted.size());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < limit && result.size() < LIMIT; i += 5) {
                var batch = sorted.subList(i, Math.min(i + 5, limit));
                var checks = batch.stream().<Callable<Boolean>>map(candidate -> () -> eligible(client, candidate)).toList();
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new Unconfirmed();
                var futures = executor.invokeAll(checks, remaining, TimeUnit.NANOSECONDS);
                for (int j = 0; j < batch.size() && result.size() < LIMIT; j++) {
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
