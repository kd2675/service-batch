package com.service.batch.service.market.flow;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

@Repository
public class FlowStore {
    private final JdbcTemplate db;
    private final TransactionTemplate write;
    private final TransactionTemplate read;

    public FlowStore(@Qualifier("crawlingMasterDatasource") DataSource source) {
        db = new JdbcTemplate(source);
        var manager = new JdbcTransactionManager(source);
        write = new TransactionTemplate(manager);
        read = new TransactionTemplate(manager);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    record Day(int number, LocalDate date, LocalDate previous, double index, String source, int revision, String digest) {}
    record Entry(int session, FlowSnapshot.Stock stock) {}
    record Observation(int selection, String code, int session, Double ratio) {}
    private static final RowMapper<Day> DAY = (rs, i) -> new Day(rs.getInt("session_no"),
            rs.getObject("trade_day", LocalDate.class), rs.getObject("previous_day", LocalDate.class),
            rs.getDouble("index_close"), rs.getString("source_id"), rs.getInt("revision"), rs.getString("digest"));

    // Every accepted edit strictly increases the sum, including backfills and corrections to older sessions.
    long generation() {
        return db.queryForObject("SELECT COALESCE(SUM(revision), 0) FROM STOCK_FLOW_DAY", Long.class);
    }

    <T> T consistent(Supplier<T> work) {
        return read.execute(status -> work.get());
    }

    List<Day> days() {
        return db.query("SELECT * FROM STOCK_FLOW_DAY ORDER BY session_no DESC", DAY);
    }

    // Called with the collector lock held. Commit metadata, coverage, ranks and all prices together.
    void save(FlowSnapshot snapshot, String digest) {
        var amount = snapshot.topRetail(false);
        var strength = snapshot.topRetail(true);
        write.executeWithoutResult(status -> {
            // Only the two ends and a possible previous revision affect the insertion.
            List<Day> days = db.query("""
                    SELECT * FROM STOCK_FLOW_DAY
                    WHERE trade_day=? OR session_no=(SELECT MIN(session_no) FROM STOCK_FLOW_DAY)
                        OR session_no=(SELECT MAX(session_no) FROM STOCK_FLOW_DAY)
                    ORDER BY session_no DESC
                    """, DAY, snapshot.tradeDay());
            Day old = days.stream().filter(d -> d.date.equals(snapshot.tradeDay())).findFirst().orElse(null);
            int session = sessionNumber(days, old, snapshot);
            if (old != null) {
                if (old.revision > snapshot.revision()) return;
                if (old.revision == snapshot.revision()) {
                    if (!digest.equals(old.digest)) throw new IllegalArgumentException("Conflicting revision");
                    return;
                }
                db.update("DELETE FROM STOCK_FLOW_DAILY WHERE session_no=?", session);
                db.update("DELETE FROM STOCK_FLOW_DAY WHERE session_no=?", session);
            }
            db.update("""
                    INSERT INTO STOCK_FLOW_DAY
                    (session_no, trade_day, previous_day, index_close, source_id, revision, digest, stock_count)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, session, snapshot.tradeDay(), snapshot.previousDay(), snapshot.indexClose(),
                    snapshot.source(), snapshot.revision(), digest, snapshot.stocks().size());
            db.batchUpdate("""
                    INSERT INTO STOCK_FLOW_DAILY
                    (session_no,code,stock_name,price_ratio,turnover,retail,foreign_net,institution,pension,private_fund,
                     amount_rank,strength_rank) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                    """, snapshot.stocks(), 250, (ps, s) -> {
                ps.setInt(1, session);
                ps.setString(2, s.code());
                ps.setString(3, s.name());
                ps.setBigDecimal(4, s.priceRatio());
                ps.setLong(5, s.turnover());
                ps.setLong(6, s.retail());
                ps.setLong(7, s.foreignNet());
                ps.setLong(8, s.institution());
                ps.setLong(9, s.pension());
                ps.setLong(10, s.privateFund());
                ps.setObject(11, amount.get(s.code()));
                ps.setObject(12, strength.get(s.code()));
            });
        });
    }

    private static int sessionNumber(List<Day> days, Day old, FlowSnapshot snapshot) {
        if (days.isEmpty()) return 1;
        Day last = days.getFirst();
        if (!last.source.equals(snapshot.source())) throw new IllegalArgumentException("Cannot mix sources");
        if (old != null) {
            if (!old.previous.equals(snapshot.previousDay())) throw new IllegalArgumentException("Changed calendar");
            return old.number;
        }
        if (last.date.equals(snapshot.previousDay())) return last.number + 1;
        Day first = days.getLast();
        if (first.previous.equals(snapshot.tradeDay())) return first.number - 1;
        throw new IllegalArgumentException("Missing intervening session");
    }

    List<Entry> entries(int from, int to) {
        return db.query("SELECT * FROM STOCK_FLOW_DAILY WHERE session_no BETWEEN ? AND ? ORDER BY session_no DESC, code",
                (rs, i) -> entry(rs), from, to);
    }

    List<Entry> history(int last, String code) {
        return db.query("""
                SELECT * FROM STOCK_FLOW_DAILY WHERE code=? AND session_no BETWEEN ? AND ? ORDER BY session_no DESC
                """, (rs, i) -> entry(rs), code, last - 4, last);
    }

    private static Entry entry(ResultSet rs) throws SQLException {
        return new Entry(rs.getInt("session_no"), stock(rs));
    }

    static FlowSnapshot.Stock stock(ResultSet rs) throws SQLException {
        return new FlowSnapshot.Stock(rs.getString("code"), rs.getString("stock_name"),
                rs.getBigDecimal("price_ratio"), rs.getLong("turnover"), rs.getLong("retail"), rs.getLong("foreign_net"),
                rs.getLong("institution"), rs.getLong("pension"), rs.getLong("private_fund"));
    }

    // Each rank is fixed on the selection day. Future prices never affect which stocks enter the sample.
    void observations(int first, int last, boolean strength, Consumer<Observation> accept) {
        String rank = strength ? "strength_rank" : "amount_rank";
        db.query("""
                SELECT s.session_no AS selected, s.code, p.session_no, p.price_ratio
                FROM STOCK_FLOW_DAILY s LEFT JOIN STOCK_FLOW_DAILY p
                    ON s.code=p.code AND p.session_no BETWEEN s.session_no+1 AND s.session_no+20
                WHERE s.session_no BETWEEN ? AND ? AND s.%s IS NOT NULL
                """.formatted(rank), (RowCallbackHandler) rs -> accept.accept(new Observation(
                rs.getInt("selected"), rs.getString("code"), rs.getInt("session_no"),
                rs.getObject("price_ratio") == null ? null : rs.getDouble("price_ratio"))), first, last);
    }
}
