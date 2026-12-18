package com.service.batch.service.market.flow;

import com.service.batch.service.market.flow.FlowSnapshot.Stock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.*;

@Repository
public class FlowWorkStore {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final FlowStore published;

    public FlowWorkStore(@Qualifier("crawlingMasterDatasource") DataSource source, FlowStore published) {
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new JdbcTransactionManager(source));
        this.published = published;
    }

    // Commit before every HTTP attempt. A crash may overcount, but cannot refund a sent request.
    void reserve(LocalDate day, int limit) {
        if (db.update("UPDATE STOCK_FLOW_QUOTA SET used_calls=used_calls+1 WHERE kst_day=? AND used_calls<?",
                day, limit) == 1) return;
        if (db.queryForObject("SELECT COUNT(*) FROM STOCK_FLOW_QUOTA WHERE kst_day=?", Integer.class, day) != 0)
            throw new IllegalStateException("Stock flow daily budget reached " + day);
        db.update("INSERT INTO STOCK_FLOW_QUOTA (kst_day,used_calls) VALUES (?,1)", day);
    }

    record Plan(LocalDate day, int revision, int count, LocalDate previous, BigDecimal index, String hash) {}
    record Target(LocalDate day, String code, String name, LocalDate previous) {}

    List<Plan> plans(LocalDate through) {
        return db.query("SELECT * FROM STOCK_FLOW_PLAN WHERE trade_day<=? ORDER BY trade_day",
                (rs, i) -> new Plan(rs.getObject("trade_day", LocalDate.class), rs.getInt("revision"),
                        rs.getInt("stock_count"), rs.getObject("previous_day", LocalDate.class),
                        rs.getBigDecimal("index_close"), rs.getString("universe_hash")), through);
    }

    void prepare(LocalDate day, int revision, Map<String,String> members) {
        if (members.isEmpty() || members.size() > 10000 || revision < 1)
            throw new IllegalArgumentException("Invalid stock flow universe");
        tx.executeWithoutResult(status -> {
            db.update("INSERT INTO STOCK_FLOW_PLAN (trade_day,revision,stock_count) VALUES (?,?,?)",
                    day, revision, members.size());
            db.batchUpdate("INSERT INTO STOCK_FLOW_STAGE (trade_day,code,stock_name) VALUES (?,?,?)",
                    members.entrySet(), 250, (ps, entry) -> {
                        ps.setObject(1, day);
                        ps.setString(2, entry.getKey());
                        ps.setString(3, entry.getValue());
                    });
        });
    }

    // Freeze the calendar, benchmark and membership across retries and worker changes.
    List<Target> pending(Plan plan, LocalDate previous, BigDecimal index) {
        var targets = new ArrayList<Target>();
        var identity = new StringBuilder(KisSettings.SOURCE).append(':').append(plan.revision()).append('\n');
        int count = db.query("SELECT code,stock_name,turnover FROM STOCK_FLOW_STAGE WHERE trade_day=? ORDER BY code",
                rs -> {
                    int rows = 0;
                    while (rs.next()) {
                        String code = rs.getString(1);
                        String name = rs.getString(2);
                        FlowSnapshot.validateIdentity(code, name);
                        identity.append(code).append(name).append('\n');
                        if (rs.getObject(3) == null) targets.add(new Target(plan.day(), code, name, previous));
                        else if (plan.hash() == null) throw new IllegalStateException("Unbound stock flow row");
                        rows++;
                    }
                    return rows;
                }, plan.day());
        if (count == 0 || count != plan.count() || count > 10000 || plan.revision() < 1)
            throw new IllegalStateException("Incomplete stock flow universe " + plan.day());
        String hash = digest(identity.toString());
        if (plan.hash() == null) {
            int changed = db.update("""
                    UPDATE STOCK_FLOW_PLAN SET previous_day=?, index_close=?, universe_hash=?
                    WHERE trade_day=? AND revision=? AND universe_hash IS NULL
                    """, previous, index, hash, plan.day(), plan.revision());
            if (changed != 1) throw new IllegalStateException("Stock flow plan changed");
        } else if (!hash.equals(plan.hash()) || !previous.equals(plan.previous()) || index.compareTo(plan.index()) != 0) {
            throw new IllegalStateException("Stock flow checkpoint changed " + plan.day());
        }
        return targets;
    }

    void checkpoint(LocalDate day, Stock stock) {
        stock.validate();
        int rows = db.update("""
                UPDATE STOCK_FLOW_STAGE SET price_ratio=?, turnover=?, retail=?, foreign_net=?, institution=?,
                  pension=?, private_fund=? WHERE trade_day=? AND code=? AND stock_name=? AND turnover IS NULL
                """, stock.priceRatio(), stock.turnover(), stock.retail(), stock.foreignNet(), stock.institution(),
                stock.pension(), stock.privateFund(), day, stock.code(), stock.name());
        if (rows != 1) throw new IllegalStateException("Stock flow checkpoint conflict " + day);
    }

    void publish(Plan plan, LocalDate today) {
        tx.executeWithoutResult(status -> {
            if (!pending(plan, plan.previous(), plan.index()).isEmpty())
                throw new IllegalStateException("Incomplete stock flow " + plan.day());
            List<Stock> stocks = db.query("""
                    SELECT * FROM STOCK_FLOW_STAGE WHERE trade_day=? AND turnover IS NOT NULL AND retail IS NOT NULL
                    AND foreign_net IS NOT NULL AND institution IS NOT NULL AND pension IS NOT NULL
                    AND private_fund IS NOT NULL ORDER BY code
                    """, (rs, i) -> FlowStore.stock(rs), plan.day());
            var snapshot = new FlowSnapshot(plan.day(), plan.previous(), "KOSPI", "KRX", KisSettings.SOURCE, plan.revision(),
                    true, plan.count(), plan.index(), stocks);
            snapshot.validate(today);
            published.save(snapshot, digest(snapshot.toString()));
            int deleted = db.update("DELETE FROM STOCK_FLOW_PLAN WHERE trade_day=? AND revision=? AND universe_hash=?",
                    plan.day(), plan.revision(), plan.hash());
            if (deleted != 1) throw new IllegalStateException("Stock flow plan changed during publication");
        });
    }

    private static String digest(String data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
