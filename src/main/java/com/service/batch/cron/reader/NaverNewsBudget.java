package com.service.batch.cron.reader;

import com.service.batch.utils.NaverApiUtil.Sort;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

@Component
public class NaverNewsBudget {
    private static final LocalDate RELEVANCE_ONLY = LocalDate.of(2027, 1, 25);
    private static final int SLOTS_PER_DAY = 384;
    static final int BASE_PER_SLOT = 5;
    private static final int EXTRA_PER_DAY = 4_500 - BASE_PER_SLOT * SLOTS_PER_DAY;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate independent;

    public NaverNewsBudget(@Qualifier("batchMasterDatasource") DataSource dataSource) {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(5);
        // A failed article write must never refund an HTTP request.
        independent = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    record Slot(LocalDateTime start, int index, int interval) {
        static Optional<Slot> at(LocalDateTime seoulTime) {
            int hour = seoulTime.getHour();
            if (hour < 6 || hour >= 23) return Optional.empty();
            int interval = hour >= 8 && hour < 18 ? 2 : 5;
            if (seoulTime.getMinute() % interval != 0) return Optional.empty();
            int first = hour < 8 ? (hour - 6) * 12
                    : hour < 18 ? 24 + (hour - 8) * 30 : 324 + (hour - 18) * 12;
            return Optional.of(new Slot(seoulTime.truncatedTo(ChronoUnit.MINUTES),
                    first + seoulTime.getMinute() / interval, interval));
        }

        boolean active(LocalDateTime now) {
            return !now.isBefore(start) && now.isBefore(start.plusMinutes(interval));
        }

        Sort sort() {
            return start.toLocalDate().isBefore(RELEVANCE_ONLY) ? Sort.DATE : Sort.SIM;
        }

        int extraOffset() {
            return index * EXTRA_PER_DAY / SLOTS_PER_DAY;
        }

        // Split the daily pool into 6 or 7 requests per run. Never borrow from later slots.
        int extraLimit() {
            return (index + 1) * EXTRA_PER_DAY / SLOTS_PER_DAY - extraOffset();
        }
    }

    Optional<Slot> claim(LocalDateTime scheduledAt, LocalDateTime now) {
        var slot = Slot.at(scheduledAt).filter(s -> s.active(now));
        if (slot.isEmpty()) return Optional.empty();
        try {
            independent.executeWithoutResult(tx -> jdbc.update(
                    "INSERT INTO BATCH_NAVER_NEWS_SLOT (slot_kst, sort_mode) VALUES (?, ?)",
                    slot.get().start(), slot.get().sort().value()));
            return slot;
        } catch (DuplicateKeyException alreadyClaimed) {
            return Optional.empty();
        }
    }

    boolean reserve(Slot slot, boolean firstPage, LocalDateTime now) {
        if (!slot.active(now)) return false;
        String sql = firstPage
                ? "UPDATE BATCH_NAVER_NEWS_SLOT SET base_calls=base_calls+1 WHERE slot_kst=? AND base_calls<?"
                : "UPDATE BATCH_NAVER_NEWS_SLOT SET extra_calls=extra_calls+1 WHERE slot_kst=? AND extra_calls<?";
        return Boolean.TRUE.equals(independent.execute(tx ->
                jdbc.update(sql, slot.start(), firstPage ? BASE_PER_SLOT : slot.extraLimit()) == 1));
    }
}
