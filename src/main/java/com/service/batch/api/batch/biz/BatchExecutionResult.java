package com.service.batch.api.batch.biz;

public enum BatchExecutionResult {
    ACCEPTED,
    COMPLETED,
    SKIPPED_ALREADY_RUNNING;

    public boolean isSkipped() {
        return this == SKIPPED_ALREADY_RUNNING;
    }
}
