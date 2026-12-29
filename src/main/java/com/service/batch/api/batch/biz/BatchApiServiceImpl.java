package com.service.batch.api.batch.biz;

import com.service.batch.cron.common.CustomJobParametersIncrementer;
import com.service.batch.cron.job.NewsJob;
import com.service.batch.cron.job.HotdealJob;
import com.service.batch.database.batch.MySqlNamedLock;
import com.service.batch.service.coin.api.biz.ins.InsCoinService;
import com.service.batch.service.lotto.biz.LottoService;
import com.service.batch.service.reset.api.biz.Reset;
import com.service.batch.service.sport.biz.ReserveSportSVC;
import com.service.batch.service.stock.biz.StockService;
import com.service.batch.service.market.flow.FlowCollector;
import com.service.batch.utils.MattermostResetState;
import com.service.batch.utils.enums.ChannelEnum;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.example.core.request.BatchExecuteRequest;
import org.example.core.request.BatchServiceRequest;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.JobParametersInvalidException;
import org.springframework.batch.core.configuration.JobRegistry;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.batch.core.launch.NoSuchJobException;
import org.springframework.batch.core.repository.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.repository.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.repository.JobRestartException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Service
@RequiredArgsConstructor
@Slf4j
public class BatchApiServiceImpl implements BatchApiService{
    private static final String LOCK_PREFIX = "service-batch:";
    private static final Logger BATCH_EVENTS = LoggerFactory.getLogger("second.operations.batch");
    private static final Set<String> SINGLE_INSTANCE_JOB_TYPES = Set.of(
            HotdealJob.INS_HOTDEAL_JOB,
            HotdealJob.SEND_HOTDEAL_JOB,
            HotdealJob.DEL_HOTDEAL_JOB,
            HotdealJob.DEL_SENT_HOTDEAL_JOB,
            NewsJob.INS_NEWS_JOB,
            NewsJob.INS_RSS_NEWS_JOB,
            NewsJob.SEND_NEWS_FLASH_JOB,
            NewsJob.ARCHIVE_NEWS_JOB,
            NewsJob.DEL_NEWS_JOB
    );
    private static final Set<String> SERVICE_JOB_TYPES = Set.of(
            "account",
            "check",
            "buy",
            "buyPension",
            "checkPension",
            "reset",
            "saveCoinDataBTC",
            "logCacheStats",
            FlowCollector.JOB,
            "beforeCheckJangsung"
    );

    private final JobLauncher jobLauncher;
    private final JobRegistry jobRegistry;

    private final LottoService lottoService;
    private final Reset reset;
    private final InsCoinService insCoinService;
    private final StockService stockService;
    private final FlowCollector flowCollector;
    private final ReserveSportSVC reserveSportSVC;
    private final MySqlNamedLock mySqlNamedLock;
    private final MattermostResetState mattermostResetState;
    @Qualifier("asyncTaskExecutor")
    private final Executor asyncTaskExecutor;
    private final AtomicInteger running = new AtomicInteger();

    @Override
    public int activeExecutions() {
        return running.get();
    }

    @Override
    public void validateExecuteRequest(BatchExecuteRequest request) throws NoSuchJobException {
        if (request == null || !StringUtils.hasText(request.getJobType())) {
            throw new IllegalArgumentException("jobType is required");
        }

        jobRegistry.getJob(request.getJobType());
    }

    @Override
    public void validateServiceRequest(BatchServiceRequest request) {
        if (request == null || !StringUtils.hasText(request.getJobType())) {
            throw new IllegalArgumentException("jobType is required");
        }

        if (!SERVICE_JOB_TYPES.contains(request.getJobType())) {
            throw new IllegalArgumentException("Unsupported service jobType: " + request.getJobType());
        }
        if ("beforeCheckJangsung".equals(request.getJobType())) {
            for (String name : List.of("year", "month", "day", "st")) {
                requiredParameter(request.getParameters(), name);
            }
        }
    }

    @Override
    public BatchExecutionResult executeAsync(BatchExecuteRequest request) throws Exception {
        validateExecuteRequest(request);
        String jobType = request.getJobType();
        log.info("Async batch execute request: jobType={}", jobType);

        BatchExecutionResult skipResult = skipResult(jobType);
        if (skipResult != null) {
            return skipResult;
        }

        if (!SINGLE_INSTANCE_JOB_TYPES.contains(jobType)) {
            asyncTaskExecutor.execute(() -> launchAsync(jobType));
            return BatchExecutionResult.ACCEPTED;
        }

        if (!mySqlNamedLock.submitIfAcquired(LOCK_PREFIX + jobType, asyncTaskExecutor, () -> launchAsync(jobType))) {
            log.info("Batch execution skipped because it is already running: {}", jobType);
            return BatchExecutionResult.SKIPPED_ALREADY_RUNNING;
        }

        return BatchExecutionResult.ACCEPTED;
    }

    @Override
    public BatchExecutionResult execute(BatchExecuteRequest request) throws Exception{
        return executeWithParameters(request, getJobParameters(), false);
    }

    @Override
    public BatchExecutionResult executePersisted(BatchExecuteRequest request, String dispatchId) throws Exception {
        JobParametersBuilder parameters = new JobParametersBuilder().addString("dispatch.id", dispatchId);
        if (request.getRequestTime() != null) {
            parameters.addLocalDateTime("scheduled.at", request.getRequestTime(), false);
        }
        return executeWithParameters(request, parameters.toJobParameters(), true);
    }

    private BatchExecutionResult executeWithParameters(BatchExecuteRequest request, JobParameters parameters,
                                                       boolean requireLock) throws Exception {
        validateExecuteRequest(request);
        String jobType = request.getJobType();
        log.info("Batch execute request: jobType={}", jobType);
        BatchExecutionResult skipResult = skipResult(jobType);
        if (skipResult != null) {
            return skipResult;
        }

        if (!requireLock && !SINGLE_INSTANCE_JOB_TYPES.contains(jobType)) {
            requireCompleted(launch(jobType, parameters));
            return BatchExecutionResult.COMPLETED;
        }

        if (!mySqlNamedLock.runIfAcquired(LOCK_PREFIX + jobType, () -> {
            requireCompleted(launch(jobType, parameters));
            return null;
        })) {
            log.info("Batch execution skipped because it is already running: {}", jobType);
            return BatchExecutionResult.SKIPPED_ALREADY_RUNNING;
        }

        return BatchExecutionResult.COMPLETED;
    }

    private BatchExecutionResult skipResult(String jobType) {
        if (NewsJob.SEND_NEWS_FLASH_JOB.equals(jobType)
                && mattermostResetState.isResetting(ChannelEnum.MATTERMOST_CHANNEL_NEWS_FLASH.getValue())) {
            log.info("Batch execution skipped during Mattermost reset: {}", jobType);
            return BatchExecutionResult.SKIPPED_RESETTING;
        }
        return null;
    }

    private void launchAsync(String jobType) {
        try {
            JobExecution execution = launch(jobType, getJobParameters());
            if (execution.getStatus() == BatchStatus.FAILED && execution.getAllFailureExceptions().isEmpty()) {
                log.error("Async batch execution failed: {}, executionId={}", jobType, execution.getId());
            }
        } catch (Exception e) {
            log.error("Async batch execution failed: {}", jobType, e);
        }
    }

    private JobExecution launch(String jobType, JobParameters parameters) throws JobExecutionAlreadyRunningException, JobRestartException,
            JobInstanceAlreadyCompleteException, JobParametersInvalidException, NoSuchJobException {
        JobExecution execution;
        long started = System.nanoTime();
        running.incrementAndGet();
        try {
            execution = jobLauncher.run(jobRegistry.getJob(jobType), parameters);
        } catch (Exception failure) {
            BATCH_EVENTS.info("event=batch_finished job={} result=FAILED durationMs={}",
                    jobType, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            throw failure;
        } finally {
            running.decrementAndGet();
        }
        log.info("Batch execution finished: jobType={}, executionId={}, status={}",
                jobType, execution.getId(), execution.getStatus());
        long durationMs = execution.getStartTime() == null || execution.getEndTime() == null
                ? TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                : Math.max(0, Duration.between(execution.getStartTime(), execution.getEndTime()).toMillis());
        boolean backlog = NewsJob.ARCHIVE_NEWS_JOB.equals(jobType) && execution.getStatus() == BatchStatus.COMPLETED
                && NewsJob.ARCHIVE_BACKLOG.equals(execution.getExitStatus().getExitCode());
        BATCH_EVENTS.info("event=batch_finished job={} result={} executionId={} durationMs={}",
                jobType, backlog ? NewsJob.ARCHIVE_BACKLOG : execution.getStatus(), execution.getId(), durationMs);
        return execution;
    }

    private void requireCompleted(JobExecution execution) {
        if (execution.getStatus() != BatchStatus.COMPLETED) {
            throw new IllegalStateException("Batch " + execution.getId() + " finished with " + execution.getStatus());
        }
    }

    @Override
    @Async("asyncTaskExecutor")
    public void serviceAsync(BatchServiceRequest request) {
        setService(request);
    }

    @Override
    public void service(BatchServiceRequest request) {
        setService(request);
    }

    private void setService(BatchServiceRequest request) {
        validateServiceRequest(request);
        String jobType = request.getJobType();
        log.info("Batch service request: jobType={}", jobType);
        long started = System.nanoTime();
        String result = "FAILED";
        running.incrementAndGet();
        try {
            switch (jobType) {
                case "account" -> lottoService.account();
                case "check" -> lottoService.check();
                case "buy" -> lottoService.buy();
                case "buyPension" -> lottoService.buyPension();
                case "checkPension" -> lottoService.checkPension();
                case "reset" -> reset.mattermostDelReset();
                case "saveCoinDataBTC" -> insCoinService.saveCoinDataBTC();
                case FlowCollector.JOB -> flowCollector.collect();
                case "logCacheStats" -> stockService.logCacheStats();
                case "beforeCheckJangsung" -> reserveSportSVC.beforeCheckJangsung(
                        requiredParameter(request.getParameters(), "year"),
                        requiredParameter(request.getParameters(), "month"),
                        requiredParameter(request.getParameters(), "day"),
                        requiredParameter(request.getParameters(), "st")
                );
                default -> throw new IllegalArgumentException("Unsupported service jobType: " + jobType);
            }
            result = "RETURNED";
        } finally {
            running.decrementAndGet();
            BATCH_EVENTS.info("event=batch_finished job={} result={} durationMs={}",
                    jobType, result, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
    }

    private String requiredParameter(Map<String, Object> parameters, String name) {
        if (parameters == null || parameters.get(name) == null || !StringUtils.hasText(parameters.get(name).toString())) {
            throw new IllegalArgumentException("Missing service parameter: " + name);
        }
        return parameters.get(name).toString();
    }

    private static JobParameters getJobParameters() {
        return new JobParametersBuilder()
                .addJobParameters(new CustomJobParametersIncrementer().getNext(new JobParameters()))
                .toJobParameters();
    }
}
