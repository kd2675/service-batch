package com.service.batch.cron.reader;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.StepExecutionListener;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.Optional;

@Component
@ConditionalOnProperty(name = "batch.dispatch.enabled", havingValue = "true")
public class NewsCollectionCheckpoint implements StepExecutionListener {
    static final String NAVER_UNTIL = "naver.news.collectedUntil";
    private final JdbcTemplate jdbc;

    public NewsCollectionCheckpoint(@Qualifier("batchMasterDatasource") DataSource batchDataSource) {
        jdbc = new JdbcTemplate(batchDataSource);
        jdbc.setQueryTimeout(5);
    }

    Optional<LocalDateTime> lastNaverCutoff() {
        return jdbc.query("SELECT collected_until FROM BATCH_NEWS_CHECKPOINT WHERE source = 'NAVER'",
                (row, index) -> row.getObject(1, LocalDateTime.class)).stream().findFirst();
    }

    @Override
    public ExitStatus afterStep(StepExecution execution) {
        if (execution.getStatus() == BatchStatus.COMPLETED && execution.getExecutionContext().containsKey(NAVER_UNTIL)) {
            LocalDateTime cutoff = LocalDateTime.parse(execution.getExecutionContext().getString(NAVER_UNTIL));
            jdbc.update("""
                    INSERT INTO BATCH_NEWS_CHECKPOINT (source, collected_until) VALUES ('NAVER', ?)
                    ON DUPLICATE KEY UPDATE collected_until = GREATEST(collected_until, ?)
                    """, cutoff, cutoff);
        }
        return null;
    }
}
