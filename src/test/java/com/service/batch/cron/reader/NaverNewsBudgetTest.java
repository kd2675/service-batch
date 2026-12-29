package com.service.batch.cron.reader;

import com.service.batch.cron.enums.NewsKeywordEnum;
import com.service.batch.cron.reader.NaverNewsBudget.Slot;
import com.service.batch.utils.NaverApiUtil.Sort;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class NaverNewsBudgetTest {
    private static final LocalDateTime DAY = LocalDateTime.of(2027, 1, 25, 0, 0);
    private final JdbcDataSource database = new JdbcDataSource();
    private NaverNewsBudget budget;

    @BeforeEach
    void init() {
        database.setURL("jdbc:h2:mem:naver-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/naver_news_slot.sql")).execute(database);
        budget = new NaverNewsBudget(database);
    }

    @Test
    void eachKoreanDayHas1920FirstPagesAnd2580ExtraCalls() {
        var slots = new ArrayList<Slot>();
        for (int minute = 0; minute < 1440; minute++) {
            var now = DAY.plusMinutes(minute).plusSeconds(10);
            var slot = Slot.at(now);
            int hour = now.getHour();
            assertThat(slot.isPresent()).as("schedule at %s", now).isEqualTo(hour >= 6 && hour < 23
                    && now.getMinute() % (hour >= 8 && hour < 18 ? 2 : 5) == 0);
            slot.ifPresent(slots::add);
        }
        assertThat(slots).hasSize(384);
        int calls = 0;
        int[] extras = new int[5];
        for (int i = 0; i < slots.size(); i++) {
            Slot slot = slots.get(i);
            assertThat(slot.index()).isEqualTo(i);
            assertThat(slot.extraLimit()).isBetween(6, 7);
            for (int j = 0; j < slot.extraLimit(); j++) extras[(slot.extraOffset() + j) % 5]++;
            calls += slot.extraLimit();
        }
        assertThat(NewsKeywordEnum.getNaverCollectionKeywords()).hasSize(NaverNewsBudget.BASE_PER_SLOT);
        assertThat(slots.size() * NaverNewsBudget.BASE_PER_SLOT).isEqualTo(1920);
        assertThat(calls).isEqualTo(2580);
        assertThat(extras).containsExactly(516, 516, 516, 516, 516);
    }

    @Test
    void usesRelevanceFromThePolicyDayAndRejectsDelayedAndUnscheduledRequests() {
        var last = DAY.minusHours(1).minusMinutes(5);
        var first = DAY.plusHours(6);
        assertThat(budget.claim(last, DAY.minusHours(1))).isEmpty();
        assertThat(budget.claim(first, first.minusSeconds(1))).isEmpty();
        assertThat(budget.claim(first.plusMinutes(1), first.plusMinutes(1))).isEmpty();
        assertThat(budget.claim(DAY, DAY)).isEmpty();
        Slot previous = budget.claim(last, last).orElseThrow();
        assertThat(previous.sort()).isEqualTo(Sort.DATE);
        assertThat(budget.reserve(previous, true, DAY.minusHours(1))).isFalse();
        assertThat(budget.claim(first, first.plusSeconds(20)).orElseThrow().sort()).isEqualTo(Sort.SIM);
        assertThat(budget.claim(first.plusDays(1), first.plusDays(1))).isPresent();
    }

    @Test
    void threeWorkersCanClaimEachSlotOnlyOnce() throws Exception {
        var start = DAY.plusHours(8);
        var ready = new CountDownLatch(3);
        try (var pool = Executors.newFixedThreadPool(3)) {
            Callable<Boolean> claim = () -> {
                var worker = new NaverNewsBudget(database);
                ready.countDown();
                ready.await();
                return worker.claim(start, start.plusSeconds(10)).isPresent();
            };
            var a = pool.submit(claim);
            var b = pool.submit(claim);
            var c = pool.submit(claim);
            assertThat(new Boolean[]{a.get(), b.get(), c.get()}).containsExactlyInAnyOrder(true, false, false);
        }
    }

    @Test
    void failedStepCannotRefundSlotsOrCallReservations() {
        var start = DAY.plusHours(6);
        var chunk = new TransactionTemplate(new DataSourceTransactionManager(database));
        chunk.executeWithoutResult(tx -> {
            Slot slot = budget.claim(start, start).orElseThrow();
            for (int i = 0; i < 5; i++) assertThat(budget.reserve(slot, true, start)).isTrue();
            assertThat(budget.reserve(slot, true, start)).isFalse();
            for (int i = 0; i < 6; i++) assertThat(budget.reserve(slot, false, start)).isTrue();
            assertThat(budget.reserve(slot, false, start)).isFalse();
            tx.setRollbackOnly();
        });
        assertThat(new NaverNewsBudget(database).claim(start.plusSeconds(30), start.plusSeconds(30))).isEmpty();
        assertThat(new JdbcTemplate(database).queryForObject(
                "SELECT SUM(base_calls + extra_calls) FROM BATCH_NAVER_NEWS_SLOT", Integer.class)).isEqualTo(11);
    }
}
