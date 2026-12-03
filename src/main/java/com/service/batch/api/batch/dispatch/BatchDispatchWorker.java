package com.service.batch.api.batch.dispatch;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.service.batch.api.batch.biz.BatchApiService;
import com.service.batch.api.batch.biz.BatchExecutionResult;
import com.service.batch.api.batch.dispatch.BatchDispatchStore.Claim;
import lombok.extern.slf4j.Slf4j;
import org.example.core.request.BatchExecuteRequest;
import org.example.core.request.BatchServiceRequest;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

import static com.service.batch.api.batch.dispatch.BatchDispatchStore.State.FAILED;
import static com.service.batch.api.batch.dispatch.BatchDispatchStore.State.SUCCEEDED;

@Slf4j
@Component
@ConditionalOnProperty(name = "batch.dispatch.enabled", havingValue = "true")
class BatchDispatchWorker {
    private final BatchDispatchStore store;
    private final BatchApiService batchApiService;
    private final ObjectMapper mapper;
    private final Executor executor;
    private final Semaphore slots = new Semaphore(1);
    private final Map<String, Claim> active = new ConcurrentHashMap<>();

    BatchDispatchWorker(BatchDispatchStore store, BatchApiService batchApiService, ObjectMapper mapper,
                        @Qualifier("asyncTaskExecutor") Executor executor) {
        this.store = store;
        this.batchApiService = batchApiService;
        this.mapper = mapper;
        this.executor = executor;
    }

    @Scheduled(fixedDelayString = "${batch.dispatch.poll-ms:1000}")
    void poll() {
        if (!slots.tryAcquire()) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    store.claimNext().ifPresent(this::execute);
                } catch (Exception e) {
                    log.error("Batch dispatch worker could not update the queue", e);
                } finally {
                    slots.release();
                }
            });
        } catch (RejectedExecutionException e) {
            slots.release();
            log.debug("Batch dispatch executor is busy");
        }
    }

    @Scheduled(fixedDelay = 5000)
    void maintainLeases() {
        active.values().forEach(store::heartbeat);
        int expired = store.markExpired();
        if (expired > 0) {
            log.warn("{} batch dispatches need reconciliation after their worker lease expired", expired);
        }
    }

    private void execute(Claim claim) {
        var run = claim.run();
        active.put(run.id(), claim);
        try {
            if (run.kind() == BatchDispatchStore.Kind.JOB) {
                var request = mapper.readValue(run.payload(), BatchExecuteRequest.class);
                BatchExecutionResult result = batchApiService.executePersisted(request, run.id());
                if (result.isSkipped()) {
                    store.defer(claim);
                    return;
                }
            } else {
                batchApiService.service(mapper.readValue(run.payload(), BatchServiceRequest.class));
            }
        } catch (Exception e) {
            log.error("Batch dispatch failed: id={}, job={}", run.id(), run.jobType(), e);
            store.finish(claim, FAILED);
            return;
        } finally {
            active.remove(run.id());
        }
        store.finish(claim, SUCCEEDED);
    }
}
