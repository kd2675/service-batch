package com.service.batch.api.batch.dispatch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.service.batch.api.batch.biz.BatchRequestConflictException;
import com.service.batch.api.batch.dispatch.BatchDispatchStore.Kind;
import com.service.batch.api.batch.dispatch.BatchDispatchStore.Run;
import org.example.core.request.BatchExecuteRequest;
import org.example.core.request.BatchServiceRequest;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Optional;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "batch.dispatch.enabled", havingValue = "true")
public class BatchDispatch implements HealthIndicator {
    private final BatchDispatchStore store;
    private final ObjectMapper mapper;

    public BatchDispatch(BatchDispatchStore store, ObjectMapper mapper) {
        this.store = store;
        this.mapper = mapper;
    }

    public Run enqueue(BatchExecuteRequest request) {
        return accept(Kind.JOB, request.getJobType(), request.getRunKey(), mapper.valueToTree(request));
    }

    public Run enqueue(BatchServiceRequest request) {
        if (BatchPurchaseGuard.isPurchase(request.getJobType())) {
            throw new IllegalArgumentException("Purchase requests must use the synchronous service endpoint");
        }
        return accept(Kind.SERVICE, request.getJobType(), request.getRunKey(), mapper.valueToTree(request));
    }

    private Run accept(Kind kind, String jobType, String requestedKey, JsonNode request) {
        String key = StringUtils.hasText(requestedKey) ? requestedKey : UUID.randomUUID().toString();
        if (!key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new IllegalArgumentException("Invalid batch run key");
        }
        Run run = store.accept(kind, jobType, key, request.toString());
        try {
            if (!mapper.readTree(run.payload()).path("parameters").equals(request.path("parameters"))) {
                throw new BatchRequestConflictException("Run key already belongs to a request with other parameters");
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored batch payload is invalid", e);
        }
        return run;
    }

    public Optional<Run> status(String id) {
        return store.find(id);
    }

    @Override
    public Health health() {
        try {
            store.checkReady();
            return Health.up().build();
        } catch (org.springframework.dao.DataAccessException e) {
            return Health.down().build();
        }
    }
}
