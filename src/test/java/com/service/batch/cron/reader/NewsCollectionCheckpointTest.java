package com.service.batch.cron.reader;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.StepExecution;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class NewsCollectionCheckpointTest {
    @Test
    void checkpointAdvancesOnlyAfterSuccessfulStepsAndNeverMovesBackwards() {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:checkpoint-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/batch_dispatch.sql")).execute(database);
        var checkpoint = new NewsCollectionCheckpoint(database);
        LocalDateTime cutoff = LocalDateTime.of(2026, 12, 3, 2, 45);

        checkpoint.afterStep(step(cutoff, BatchStatus.FAILED));
        assertThat(checkpoint.lastNaverCutoff()).isEmpty();
        checkpoint.afterStep(step(cutoff, BatchStatus.COMPLETED));
        checkpoint.afterStep(step(cutoff.minusMinutes(10), BatchStatus.COMPLETED));
        assertThat(checkpoint.lastNaverCutoff()).contains(cutoff);
    }

    private StepExecution step(LocalDateTime cutoff, BatchStatus status) {
        var step = new StepExecution("insNewsStep", new JobExecution(1L));
        step.getExecutionContext().putString(NewsCollectionCheckpoint.NAVER_UNTIL, cutoff.toString());
        step.setStatus(status);
        return step;
    }
}
