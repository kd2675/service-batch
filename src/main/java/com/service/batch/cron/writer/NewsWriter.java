package com.service.batch.cron.writer;

import com.service.batch.cron.common.BasicWriter;
import com.service.batch.cron.job.NewsJob;
import com.service.batch.cron.step.NewsStep;
import com.service.batch.database.batch.MySqlNamedLock;
import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.database.crawling.repository.NewsREP;
import jakarta.persistence.EntityManagerFactory;
import lombok.RequiredArgsConstructor;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.scope.context.StepSynchronizationManager;
import org.springframework.batch.item.Chunk;
import org.springframework.batch.item.database.JpaItemWriter;
import org.springframework.batch.item.database.builder.JpaItemWriterBuilder;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;

@Configuration
@RequiredArgsConstructor
public class NewsWriter {
    public static final String JPA_ITEM_WRITER = "jpaItemWriter";
    public static final String NEW_ARTICLE_WRITER = "newArticleWriter";

    private final NewsREP newsREP;
    private final MySqlNamedLock namedLock;

    @Bean(name = JPA_ITEM_WRITER)
    @StepScope
    public JpaItemWriter<NewsEntity> jpaItemWriter(@Qualifier("crawlingEntityManagerFactory") EntityManagerFactory entityManagerFactory) {
        return new JpaItemWriterBuilder<NewsEntity>()
                .entityManagerFactory(entityManagerFactory)
                .build();
    }

    @Bean(name = NEW_ARTICLE_WRITER)
    @StepScope
    public BasicWriter<NewsEntity> newArticleWriter(@Qualifier(JPA_ITEM_WRITER) JpaItemWriter<NewsEntity> delegate) {
        return new BasicWriter<NewsEntity>() {
            @Override
            public void write(Chunk<? extends NewsEntity> chunk) throws Exception {
                if (chunk.isEmpty()) {
                    return;
                }
                var articles = new LinkedHashMap<String, NewsEntity>();
                chunk.forEach(article -> articles.putIfAbsent(article.getLink(), article));

                // Both collectors hold this lock through the chunk commit.
                namedLock.holdUntilTransactionCompletes("service-batch:news-insert");
                newsREP.findExistingLinksForUpdate(articles.keySet()).forEach(articles::remove);
                if (!articles.isEmpty()) {
                    delegate.write(new Chunk<>(articles.values().stream().toList()));
                }
                recordCounts(chunk.size(), articles.size());
            }
        };
    }

    // A retried chunk can be written more than once. Only report committed writes, without article data.
    private static void recordCounts(int received, int added) {
        var context = StepSynchronizationManager.getContext();
        if (context == null || !TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.isActualTransactionActive()) return;
        String job = switch (context.getStepExecution().getStepName()) {
            case NewsStep.INS_NEWS_STEP -> NewsJob.INS_NEWS_JOB;
            case NewsStep.INS_RSS_NEWS_STEP -> NewsJob.INS_RSS_NEWS_JOB;
            default -> null;
        };
        if (job == null) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                LoggerFactory.getLogger("second.operations.batch").info(
                        "event=news_store job={} result=COMMITTED observed={} added={}", job, received, added);
            }
        });
    }
}
