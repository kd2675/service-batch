package com.service.batch.cron.step;

import com.service.batch.cron.reader.MattermostReader;
import com.service.batch.cron.writer.MattermostComposeWriter;
import com.service.batch.database.crawling.entity.MattermostSentEntity;
import com.service.batch.hotdeal.HotdealCollector;
import com.service.batch.hotdeal.HotdealNotifications;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.configuration.annotation.JobScope;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.item.database.JpaPagingItemReader;
import org.springframework.batch.item.support.CompositeItemWriter;
import org.springframework.batch.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.interceptor.DefaultTransactionAttribute;

@Configuration
public class HotdealStep {
    public static final String INS_HOTDEAL_STEP = "insHotdealStep";
    public static final String SEND_HOTDEAL_STEP = "sendHotdealStep";
    public static final String DEL_SENT_HOTDEAL_STEP = "delSentHotdealStep";
    public static final String DEL_HOTDEAL_STEP = "delHotdealStep";

    @Bean(name = INS_HOTDEAL_STEP)
    public Step insHotdealStep(JobRepository repository, HotdealCollector collector,
                               @Qualifier("crawlingTransactionManager") PlatformTransactionManager manager) {
        // No database transaction while waiting for HTTP. Each feed commits its own snapshot and checkpoint.
        return new StepBuilder(INS_HOTDEAL_STEP, repository)
                .tasklet((contribution, context) -> {
                    contribution.incrementWriteCount(collector.collect());
                    return RepeatStatus.FINISHED;
                }, manager)
                .transactionAttribute(new DefaultTransactionAttribute(TransactionDefinition.PROPAGATION_NOT_SUPPORTED))
                .build();
    }

    @Bean(name = SEND_HOTDEAL_STEP)
    public Step sendHotdealStep(JobRepository repository, HotdealNotifications notifications,
                                @Qualifier("crawlingTransactionManager") PlatformTransactionManager manager) {
        return new StepBuilder(SEND_HOTDEAL_STEP, repository)
                .tasklet((contribution, context) -> {
                    contribution.incrementWriteCount(notifications.queue());
                    return RepeatStatus.FINISHED;
                }, manager).build();
    }

    @Bean(name = DEL_HOTDEAL_STEP)
    public Step delHotdealStep(JobRepository repository, HotdealNotifications notifications,
                               @Qualifier("crawlingTransactionManager") PlatformTransactionManager manager) {
        return new StepBuilder(DEL_HOTDEAL_STEP, repository)
                .tasklet((contribution, context) -> {
                    notifications.cleanup();
                    return RepeatStatus.FINISHED;
                }, manager).build();
    }

    @Bean(name = DEL_SENT_HOTDEAL_STEP)
    @JobScope
    public Step delSentHotdealStep(
            JobRepository jobRepository,
            @Qualifier("crawlingTransactionManager") PlatformTransactionManager platformTransactionManager,
            @Qualifier(MattermostReader.FIND_BY_CATEGORY_IS_HOTDEAL) JpaPagingItemReader<MattermostSentEntity> itemReader,
            @Qualifier(MattermostComposeWriter.DEL_MATTERMOST_UTIL_BY_ID_AND_DEL_ALL_MATTERMOST_SENT) CompositeItemWriter<MattermostSentEntity> itemCompose
    ) {
        return new StepBuilder(DEL_SENT_HOTDEAL_STEP, jobRepository)
                .<MattermostSentEntity, MattermostSentEntity>chunk(100, platformTransactionManager)
                .reader(itemReader)
                .writer(itemCompose)
                .build();
    }
}
