package com.service.batch.api.batch.dispatch;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.service.batch.api.batch.biz.BatchRequestConflictException;
import com.service.batch.api.batch.biz.BatchApiService;
import com.service.batch.api.batch.biz.BatchExecutionResult;
import com.service.batch.api.batch.dispatch.BatchDispatchStore.Kind;
import com.service.batch.api.batch.dispatch.BatchDispatchStore.State;
import org.example.core.request.BatchExecuteRequest;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class BatchDispatchStoreTest {
    private JdbcDataSource dataSource;
    private BatchDispatchStore store;

    @BeforeEach
    void createDatabase() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:dispatch-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/batch_dispatch.sql")).execute(dataSource);
        store = new BatchDispatchStore(dataSource);
    }

    @Test
    void oneReplicaClaimsTheCommittedRequestAndAnotherSeesItsFinalState() throws Exception {
        var accepted = store.accept(Kind.JOB, "insNewsJob", "cron:2026-12-03T02:44", "{}");
        BatchDispatchStore otherReplica = new BatchDispatchStore(dataSource);
        assertThat(otherReplica.accept(Kind.JOB, "insNewsJob", "cron:2026-12-03T02:44", "{}").id())
                .isEqualTo(accepted.id());

        CountDownLatch start = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> { start.await(); return store.claimNext(); });
            var second = threads.submit(() -> { start.await(); return otherReplica.claimNext(); });
            start.countDown();
            var a = first.get();
            var b = second.get();
            assertThat(a.isPresent() ^ b.isPresent()).isTrue();
            store.finish(a.orElseGet(b::orElseThrow), State.SUCCEEDED);
        }
        assertThat(otherReplica.find(accepted.id()).orElseThrow().state()).isEqualTo(State.SUCCEEDED);
    }

    @Test
    void expiredWorkRemainsVisibleForReviewAndCannotBeClaimedAgain() {
        var accepted = store.accept(Kind.SERVICE, "logCacheStats", "logCacheStats:1", "{}");
        var claim = store.claimNext().orElseThrow();
        new JdbcTemplate(dataSource).update("""
                UPDATE BATCH_DISPATCH SET lease_until = TIMESTAMPADD(SECOND, -10, CURRENT_TIMESTAMP(6)) WHERE run_id = ?
                """, accepted.id());

        assertThat(store.markExpired()).isEqualTo(1);
        assertThat(store.find(accepted.id()).orElseThrow().state()).isEqualTo(State.REVIEW);
        assertThat(store.claimNext()).isEmpty();
        store.finish(claim, State.SUCCEEDED);
        assertThat(store.find(accepted.id()).orElseThrow().state()).isEqualTo(State.SUCCEEDED);
    }

    @Test
    void deferralFencesTheOldClaim() {
        var accepted = store.accept(Kind.JOB, "insNewsJob", "news:1", "{}");
        var firstClaim = store.claimNext().orElseThrow();
        store.defer(firstClaim);
        assertThat(store.claimNext()).isEmpty();
        new JdbcTemplate(dataSource).update("UPDATE BATCH_DISPATCH SET available_at = CURRENT_TIMESTAMP(6) WHERE run_id = ?", accepted.id());
        var nextClaim = store.claimNext().orElseThrow();
        store.finish(firstClaim, State.SUCCEEDED);
        assertThat(store.find(accepted.id()).orElseThrow().state()).isEqualTo(State.RUNNING);
        store.finish(nextClaim, State.SUCCEEDED);
        assertThat(store.find(accepted.id()).orElseThrow().state()).isEqualTo(State.SUCCEEDED);
    }

    @Test
    void anotherWorkerResumesAQueuedJobAndDefersItWhileItsBatchLockIsBusy() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        var accepted = new BatchDispatch(store, mapper).enqueue(
                BatchExecuteRequest.builder().jobType("insNewsJob").runKey("news:4").build());
        BatchDispatchStore restartedWorkerStore = new BatchDispatchStore(dataSource);
        BatchApiService batch = mock(BatchApiService.class);
        when(batch.executePersisted(any(), eq(accepted.id())))
                .thenReturn(BatchExecutionResult.SKIPPED_ALREADY_RUNNING, BatchExecutionResult.COMPLETED);
        var worker = new BatchDispatchWorker(restartedWorkerStore, batch, mapper, Runnable::run);

        worker.poll();
        assertThat(store.find(accepted.id()).orElseThrow().state()).isEqualTo(State.QUEUED);
        new JdbcTemplate(dataSource).update("UPDATE BATCH_DISPATCH SET available_at = CURRENT_TIMESTAMP(6) WHERE run_id = ?", accepted.id());
        worker.poll();
        worker.poll();
        assertThat(store.find(accepted.id()).orElseThrow().state()).isEqualTo(State.SUCCEEDED);
        verify(batch, times(2)).executePersisted(any(), eq(accepted.id()));
    }

    @Test
    void duplicateRunKeyRequiresTheSameParameters() {
        BatchDispatch dispatch = new BatchDispatch(store, new ObjectMapper());
        var request = BatchExecuteRequest.builder().jobType("insNewsJob").runKey("news:1")
                .parameters(Map.of("region", "KR")).build();
        var accepted = dispatch.enqueue(request);
        assertThat(dispatch.enqueue(request).id()).isEqualTo(accepted.id());
        request.setParameters(Map.of("region", "US"));
        assertThatThrownBy(() -> dispatch.enqueue(request)).isInstanceOf(BatchRequestConflictException.class);
    }

    @Test
    void purchaseNeverRunsAgainAfterSuccessOrAnAmbiguousFailure() {
        BatchPurchaseGuard guard = new BatchPurchaseGuard(store);
        guard.execute("buy", () -> {});
        guard.execute("buy", () -> { throw new AssertionError("duplicate purchase"); });
        assertThatThrownBy(() -> guard.execute("buyPension", () -> {
            throw new IllegalStateException("receipt not returned");
        })).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> guard.execute("buyPension", () -> {
            throw new AssertionError("purchase in review was replayed");
        })).isInstanceOf(BatchRequestConflictException.class);
        assertThat(store.claimNext()).isEmpty();
    }
}
