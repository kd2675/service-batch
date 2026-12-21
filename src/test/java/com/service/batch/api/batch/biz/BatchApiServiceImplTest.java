package com.service.batch.api.batch.biz;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.service.batch.database.batch.MySqlNamedLock;
import com.service.batch.service.coin.api.biz.ins.InsCoinService;
import com.service.batch.service.lotto.biz.LottoService;
import com.service.batch.service.market.flow.FlowCollector;
import com.service.batch.service.reset.api.biz.Reset;
import com.service.batch.service.sport.biz.ReserveSportSVC;
import com.service.batch.service.stock.biz.StockService;
import com.service.batch.utils.MattermostResetState;
import org.example.core.request.BatchExecuteRequest;
import org.example.core.request.BatchServiceRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.configuration.JobRegistry;
import org.springframework.batch.core.launch.JobLauncher;

import java.util.concurrent.Callable;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BatchApiServiceImplTest {
    @Mock
    private JobLauncher jobLauncher;
    @Mock
    private JobRegistry jobRegistry;
    @Mock
    private LottoService lottoService;
    @Mock
    private Reset reset;
    @Mock
    private InsCoinService insCoinService;
    @Mock
    private StockService stockService;
    @Mock
    private FlowCollector flowCollector;
    @Mock
    private ReserveSportSVC reserveSportSVC;
    @Mock
    private MySqlNamedLock mySqlNamedLock;
    @Mock
    private MattermostResetState mattermostResetState;
    @Mock
    private Executor asyncTaskExecutor;
    @InjectMocks
    private BatchApiServiceImpl service;

    @Test
    void scheduledServiceRequestRunsStockCollector() {
        service.serviceAsync(BatchServiceRequest.builder().jobType("importStockFlow").build());
        verify(flowCollector).collect();
    }

    @Test
    void skipsNewsFlashBeforeCreatingMetadataDuringReset() throws Exception {
        BatchExecuteRequest request = BatchExecuteRequest.sendNewsFlashJob();
        when(jobRegistry.getJob("sendNewsFlashJob")).thenReturn(org.mockito.Mockito.mock(Job.class));
        when(mattermostResetState.isResetting(any())).thenReturn(true);

        BatchExecutionResult result = service.execute(request);

        assertThat(result).isEqualTo(BatchExecutionResult.SKIPPED_RESETTING);
        verify(jobLauncher, never()).run(any(), any());
        verify(mySqlNamedLock, never()).runIfAcquired(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"delNewsJob", "archiveNewsJob"})
    void cleanupAndArchivalUseIndependentLocksOnAllPaths(String jobType) throws Exception {
        var request = BatchExecuteRequest.builder().jobType(jobType).build();
        when(jobRegistry.getJob(jobType)).thenReturn(org.mockito.Mockito.mock(Job.class));
        assertThat(service.executeAsync(request)).isEqualTo(BatchExecutionResult.SKIPPED_ALREADY_RUNNING);
        assertThat(service.execute(request)).isEqualTo(BatchExecutionResult.SKIPPED_ALREADY_RUNNING);
        assertThat(service.executePersisted(request, "run")).isEqualTo(BatchExecutionResult.SKIPPED_ALREADY_RUNNING);
        verify(mySqlNamedLock).submitIfAcquired(eq("service-batch:" + jobType), eq(asyncTaskExecutor), any());
        verify(mySqlNamedLock, org.mockito.Mockito.times(2)).runIfAcquired(eq("service-batch:" + jobType), any());
        verify(jobLauncher, never()).run(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "BACKLOG", "FAILED"})
    void reportsBacklogOnlyWhenTheArchiveCommittedSuccessfully(String expected) throws Exception {
        Job job = org.mockito.Mockito.mock(Job.class);
        var execution = new JobExecution(42L);
        execution.setStatus("FAILED".equals(expected) ? BatchStatus.FAILED : BatchStatus.COMPLETED);
        execution.setExitStatus("COMPLETED".equals(expected) ? ExitStatus.COMPLETED : new ExitStatus("BACKLOG"));
        when(jobRegistry.getJob("archiveNewsJob")).thenReturn(job);
        when(jobLauncher.run(eq(job), any())).thenReturn(execution);
        when(mySqlNamedLock.submitIfAcquired(eq("service-batch:archiveNewsJob"), eq(asyncTaskExecutor), any()))
                .thenAnswer(call -> {
                    call.<Runnable>getArgument(2).run();
                    return true;
                });
        Logger events = (Logger) LoggerFactory.getLogger("second.operations.batch");
        var log = new ListAppender<ILoggingEvent>();
        log.start();
        events.addAppender(log);
        try {
            service.executeAsync(BatchExecuteRequest.builder().jobType("archiveNewsJob").build());
            assertThat(log.list).extracting(ILoggingEvent::getFormattedMessage).singleElement()
                    .asString().startsWith("event=batch_finished job=archiveNewsJob result=" + expected + " executionId=42 ");
        } finally {
            events.detachAppender(log);
            log.stop();
        }
    }

    @Test
    void skipsWhenAnotherInstanceIsRunningTheJob() throws Exception {
        BatchExecuteRequest request = BatchExecuteRequest.insNewsJob();
        when(jobRegistry.getJob("insNewsJob")).thenReturn(org.mockito.Mockito.mock(Job.class));
        when(mySqlNamedLock.runIfAcquired(eq("service-batch:insNewsJob"), any())).thenReturn(false);

        BatchExecutionResult result = service.execute(request);

        assertThat(result).isEqualTo(BatchExecutionResult.SKIPPED_ALREADY_RUNNING);
        verify(jobLauncher, never()).run(any(), any());
    }

    @Test
    void launchesAndReportsTheJobWhileHoldingTheLock() throws Exception {
        BatchExecuteRequest request = BatchExecuteRequest.insNewsJob();
        Job job = org.mockito.Mockito.mock(Job.class);
        JobExecution execution = org.mockito.Mockito.mock(JobExecution.class);
        when(jobRegistry.getJob("insNewsJob")).thenReturn(job);
        when(jobLauncher.run(eq(job), any(JobParameters.class))).thenReturn(execution);
        when(execution.getStatus()).thenReturn(BatchStatus.COMPLETED);
        when(mySqlNamedLock.runIfAcquired(eq("service-batch:insNewsJob"), any())).thenAnswer(invocation -> {
            Callable<?> action = invocation.getArgument(1);
            action.call();
            return true;
        });

        BatchExecutionResult result = service.execute(request);

        assertThat(result).isEqualTo(BatchExecutionResult.COMPLETED);
        verify(jobLauncher).run(eq(job), any(JobParameters.class));
    }

    @Test
    void launcherReturningFailedStatusCannotBeReportedAsCompleted() throws Exception {
        BatchExecuteRequest request = BatchExecuteRequest.builder().jobType("regularJob").build();
        Job job = org.mockito.Mockito.mock(Job.class);
        JobExecution execution = org.mockito.Mockito.mock(JobExecution.class);
        when(jobRegistry.getJob("regularJob")).thenReturn(job);
        when(jobLauncher.run(eq(job), any(JobParameters.class))).thenReturn(execution);
        when(execution.getStatus()).thenReturn(BatchStatus.FAILED);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.execute(request))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("FAILED");
    }

    @Test
    void asyncRequestSkipsBeforeItCanQueueWhenLockIsHeld() throws Exception {
        BatchExecuteRequest request = BatchExecuteRequest.insNewsJob();
        when(jobRegistry.getJob("insNewsJob")).thenReturn(org.mockito.Mockito.mock(Job.class));
        when(mySqlNamedLock.submitIfAcquired(eq("service-batch:insNewsJob"), eq(asyncTaskExecutor), any()))
                .thenReturn(false);

        BatchExecutionResult result = service.executeAsync(request);

        assertThat(result).isEqualTo(BatchExecutionResult.SKIPPED_ALREADY_RUNNING);
        verify(jobLauncher, never()).run(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void keepsTheFailedResultAndLogsOnlyWhenTheBatchHasNoRecordedCause(boolean hasRecordedCause) throws Exception {
        Job job = org.mockito.Mockito.mock(Job.class);
        JobExecution execution = new JobExecution(10323925L);
        execution.setStatus(BatchStatus.FAILED);
        if (hasRecordedCause) {
            execution.createStepExecution("insNewsStep").addFailureException(new IllegalStateException("Naver 429"));
        }
        when(jobRegistry.getJob("insNewsJob")).thenReturn(job);
        when(jobLauncher.run(eq(job), any(JobParameters.class))).thenReturn(execution);
        runAsyncNewsTaskInline();
        Logger worker = (Logger) LoggerFactory.getLogger(BatchApiServiceImpl.class);
        Logger events = (Logger) LoggerFactory.getLogger("second.operations.batch");
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        worker.addAppender(log);
        events.addAppender(log);
        try {
            assertThat(service.executeAsync(BatchExecuteRequest.insNewsJob())).isEqualTo(BatchExecutionResult.ACCEPTED);
            assertThat(log.list.stream().filter(event -> event.getLevel() == Level.ERROR).toList())
                    .hasSize(hasRecordedCause ? 0 : 1);
            assertThat(log.list).extracting(ILoggingEvent::getFormattedMessage).anyMatch(
                    message -> message.matches("event=batch_finished job=insNewsJob result=FAILED executionId=10323925 durationMs=[0-9]+"));
        } finally {
            worker.detachAppender(log);
            events.detachAppender(log);
            log.stop();
        }
    }

    @Test
    void logsLauncherExceptionsFromTheBatchService() throws Exception {
        Job job = org.mockito.Mockito.mock(Job.class);
        when(jobRegistry.getJob("insNewsJob")).thenReturn(job);
        when(jobLauncher.run(eq(job), any(JobParameters.class))).thenThrow(new IllegalStateException("Unable to start batch"));
        runAsyncNewsTaskInline();
        Logger worker = (Logger) LoggerFactory.getLogger(BatchApiServiceImpl.class);
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        worker.addAppender(log);
        try {
            assertThat(service.executeAsync(BatchExecuteRequest.insNewsJob())).isEqualTo(BatchExecutionResult.ACCEPTED);
            assertThat(log.list.stream().filter(event -> event.getLevel() == Level.ERROR))
                    .singleElement().satisfies(event -> {
                        assertThat(event.getFormattedMessage()).isEqualTo("Async batch execution failed: insNewsJob");
                        assertThat(event.getThrowableProxy().getMessage()).isEqualTo("Unable to start batch");
                    });
        } finally {
            worker.detachAppender(log);
            log.stop();
        }
    }

    private void runAsyncNewsTaskInline() throws Exception {
        when(mySqlNamedLock.submitIfAcquired(eq("service-batch:insNewsJob"), eq(asyncTaskExecutor), any()))
                .thenAnswer(invocation -> {
                    Runnable action = invocation.getArgument(2);
                    action.run();
                    return true;
                });
    }

    @Test
    void routesPensionPurchaseServiceRequest() {
        service.service(BatchServiceRequest.buyPension());

        verify(lottoService).buyPension();
    }

    @Test
    void routesPensionCheckWithoutPurchasing() {
        service.service(BatchServiceRequest.checkPension());

        verify(lottoService).checkPension();
        verify(lottoService, never()).buyPension();
        verify(lottoService, never()).buy();
    }

    @Test
    void recordsServiceReturnAndFailureWithoutLoggingParameters() {
        Logger events = (Logger) LoggerFactory.getLogger("second.operations.batch");
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        events.addAppender(log);
        var failure = new IllegalStateException("private test detail");
        doThrow(failure).when(lottoService).checkPension();
        try {
            service.service(BatchServiceRequest.saveCoinDataBTC());
            assertThatThrownBy(() -> service.service(BatchServiceRequest.checkPension())).isSameAs(failure);
            assertThat(log.list).extracting(ILoggingEvent::getFormattedMessage).satisfiesExactly(
                    message -> assertThat(message).matches("event=batch_finished job=saveCoinDataBTC result=RETURNED durationMs=[0-9]+"),
                    message -> assertThat(message).matches("event=batch_finished job=checkPension result=FAILED durationMs=[0-9]+")
            );
            assertThat(service.activeExecutions()).isZero();
        } finally {
            events.detachAppender(log);
            log.stop();
        }
    }
}
