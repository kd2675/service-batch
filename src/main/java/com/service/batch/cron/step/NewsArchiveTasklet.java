package com.service.batch.cron.step;

import com.service.batch.cron.job.NewsJob;
import com.service.batch.database.crawling.repository.NewsREP;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.StepContribution;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.repeat.RepeatStatus;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

final class NewsArchiveTasklet implements Tasklet {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final int BATCH_SIZE = 250;
    private static final int MAX_BATCHES = 12;
    private final NewsREP news;
    private final LocalDateTime cutoff;

    NewsArchiveTasklet(NewsREP news) {
        this.news = news;
        this.cutoff = LocalDateTime.now(SEOUL).minusDays(3).truncatedTo(ChronoUnit.MICROS);
    }

    // Each invocation is a separate crawlingTransactionManager transaction. Resume from the oldest
    // remaining row, never an offset into a shrinking table or a checkpoint in the other database.
    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext context) {
        var ids = news.lockArchiveIds(cutoff, BATCH_SIZE);
        int size = ids.size();
        if (size == 0) return RepeatStatus.FINISHED;

        int copied = news.copyArchiveRows(ids, LocalDateTime.now(SEOUL));
        if (copied != size) throw new IllegalStateException("Archive insert count mismatch: " + copied + "/" + size);
        int deleted = news.deleteArchivedRows(ids);
        if (deleted != size) throw new IllegalStateException("Archive delete count mismatch: " + deleted + "/" + size);

        for (int i = 0; i < size; i++) contribution.incrementReadCount();
        contribution.incrementWriteCount(size);
        if (size < BATCH_SIZE) return RepeatStatus.FINISHED;
        if (contribution.getStepExecution().getCommitCount() + 1 >= MAX_BATCHES) {
            // A full last chunk alone does not imply a backlog. Check the same cutoff after DELETE.
            if (!news.lockArchiveIds(cutoff, 1).isEmpty()) {
                contribution.setExitStatus(new ExitStatus(NewsJob.ARCHIVE_BACKLOG));
            }
            return RepeatStatus.FINISHED;
        }
        return RepeatStatus.CONTINUABLE;
    }
}
