package com.service.batch.api.batch.act;

import com.service.batch.api.batch.biz.BatchApiService;
import com.service.batch.api.batch.biz.BatchExecutionResult;
import com.service.batch.api.batch.biz.BatchRequestConflictException;
import com.service.batch.api.batch.dispatch.BatchDispatch;
import com.service.batch.api.batch.dispatch.BatchDispatchStore.Run;
import com.service.batch.api.batch.dispatch.BatchDispatchStore.State;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.core.request.BatchExecuteRequest;
import org.example.core.request.BatchServiceRequest;
import org.example.core.response.base.dto.ResponseDTO;
import org.example.core.response.base.vo.Code;
import org.springframework.batch.core.repository.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.repository.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.JobParametersInvalidException;
import org.springframework.batch.core.launch.NoSuchJobException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.concurrent.RejectedExecutionException;

@RestController
@RequestMapping("/service/batch/api")
@RequiredArgsConstructor
@Slf4j
public class BatchApiController {
    private final BatchApiService batchApiService;
    private final ObjectProvider<BatchDispatch> dispatchProvider;

    @PostMapping("/gateway/executeAsync")
    public ResponseEntity<?> executeAsync(@RequestBody BatchExecuteRequest request) throws Exception {
        BatchDispatch dispatch = dispatchProvider.getIfAvailable();
        if (dispatch == null) {
            return executionResponse(batchApiService.executeAsync(request));
        }
        batchApiService.validateExecuteRequest(request);
        return dispatchResponse(dispatch.enqueue(request));
    }

    @PostMapping("/gateway/execute")
    public ResponseEntity<ResponseDTO> execute(@RequestBody BatchExecuteRequest request) throws Exception {
        return executionResponse(batchApiService.execute(request));
    }

    @PostMapping("/gateway/serviceAsync")
    public ResponseEntity<?> serviceAsync(@RequestBody BatchServiceRequest request) {
        batchApiService.validateServiceRequest(request);
        BatchDispatch dispatch = dispatchProvider.getIfAvailable();
        if (dispatch != null) {
            return dispatchResponse(dispatch.enqueue(request));
        }
        batchApiService.serviceAsync(request);
        return response(true, Code.OK_ASYNC);
    }

    @PostMapping("/gateway/service")
    public ResponseEntity<ResponseDTO> service(@RequestBody BatchServiceRequest request) {
        batchApiService.service(request);
        return response(true, Code.OK);
    }

    @GetMapping("/gateway/status/{requestId}")
    public ResponseEntity<?> status(@PathVariable String requestId) {
        BatchDispatch dispatch = dispatchProvider.getIfAvailable();
        if (dispatch != null) {
            var run = dispatch.status(requestId);
            if (run.isPresent()) {
                return ResponseEntity.ok(new DispatchResponse(run.get(), Code.OK));
            }
        }
        return response(false, Code.NOT_FOUND);
    }

    @ExceptionHandler({IllegalArgumentException.class, NoSuchJobException.class,
            JobParametersInvalidException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ResponseDTO> invalidRequest() {
        return response(false, Code.BAD_REQUEST);
    }

    @ExceptionHandler({BatchRequestConflictException.class, JobExecutionAlreadyRunningException.class,
            JobInstanceAlreadyCompleteException.class})
    ResponseEntity<ResponseDTO> conflict() {
        return response(false, Code.CONFLICT);
    }

    @ExceptionHandler({RejectedExecutionException.class, DataAccessResourceFailureException.class,
            TransientDataAccessException.class, SQLException.class})
    ResponseEntity<ResponseDTO> temporarilyUnavailable(Exception failure) {
        log.warn("Batch request could not be executed", failure);
        return ResponseEntity.status(Code.SERVICE_UNAVAILABLE.getHttpStatus()).header("Retry-After", "5")
                .body(ResponseDTO.of(false, Code.SERVICE_UNAVAILABLE));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ResponseDTO> executionFailed(Exception failure) {
        log.error("Batch request failed", failure);
        return response(false, Code.INTERNAL_SERVER_ERROR);
    }

    private ResponseEntity<DispatchResponse> dispatchResponse(Run run) {
        Code code = run.state() == State.QUEUED || run.state() == State.RUNNING ? Code.OK_ASYNC : Code.OK;
        return ResponseEntity.status(code.getHttpStatus()).body(new DispatchResponse(run, code));
    }

    private ResponseEntity<ResponseDTO> response(boolean success, Code code) {
        return ResponseEntity.status(code.getHttpStatus())
                .body(ResponseDTO.of(success, code));
    }

    private ResponseEntity<ResponseDTO> executionResponse(BatchExecutionResult result) {
        if (result.isSkipped()) {
            return response(true, Code.OK_SKIPPED);
        }
        return response(true, result == BatchExecutionResult.ACCEPTED ? Code.OK_ASYNC : Code.OK);
    }

    record DispatchResponse(boolean success, int code, String message, String requestId, State status,
                            LocalDateTime acceptedAt, LocalDateTime startedAt, LocalDateTime finishedAt) {
        DispatchResponse(Run run, Code code) {
            this(run.state() != State.FAILED && run.state() != State.REVIEW, code.getCode(), code.getMessage(),
                    run.id(), run.state(), run.acceptedAt(), run.startedAt(), run.finishedAt());
        }
    }
}
