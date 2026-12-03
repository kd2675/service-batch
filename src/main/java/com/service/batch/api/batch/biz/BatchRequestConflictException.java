package com.service.batch.api.batch.biz;

public class BatchRequestConflictException extends RuntimeException {
    public BatchRequestConflictException(String message) {
        super(message);
    }
}
