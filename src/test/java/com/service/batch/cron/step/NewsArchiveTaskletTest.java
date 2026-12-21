package com.service.batch.cron.step;

import com.service.batch.database.crawling.repository.NewsREP;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.repeat.RepeatStatus;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class NewsArchiveTaskletTest {
    private final NewsREP news = mock(NewsREP.class);
    private final StepExecution step = new StepExecution("archive", new JobExecution(1L));

    @Test
    void freezesSeoulCutoffAndBoundsBacklogWork() {
        var ids = LongStream.rangeClosed(1, 250).boxed().toList();
        when(news.lockArchiveIds(any(), eq(250))).thenReturn(ids);
        when(news.copyArchiveRows(eq(ids), any())).thenReturn(250);
        when(news.deleteArchivedRows(ids)).thenReturn(250);
        var seoul = ZoneId.of("Asia/Seoul");
        var earliest = LocalDateTime.now(seoul).minusDays(3).truncatedTo(ChronoUnit.MICROS);
        var task = new NewsArchiveTasklet(news);
        var latest = LocalDateTime.now(seoul).minusDays(3);
        for (int i = 1; i <= 12; i++) {
            assertThat(task.execute(step.createStepContribution(), null))
                    .isEqualTo(i == 12 ? RepeatStatus.FINISHED : RepeatStatus.CONTINUABLE);
            step.incrementCommitCount();
        }
        var dates = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(news, times(12)).lockArchiveIds(dates.capture(), eq(250));
        verify(news).lockArchiveIds(dates.getValue(), 1);
        assertThat(dates.getAllValues()).containsOnly(dates.getValue());
        assertThat(dates.getValue()).isBetween(earliest, latest);
    }

    @Test
    void partialInsertNeverReachesDelete() {
        var ids = List.of(4L, 2L);
        when(news.lockArchiveIds(any(), anyInt())).thenReturn(ids);
        when(news.copyArchiveRows(eq(ids), any())).thenReturn(1);
        var task = new NewsArchiveTasklet(news);
        assertThatThrownBy(() -> task.execute(step.createStepContribution(), null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("1/2");
        verify(news, never()).deleteArchivedRows(anyList());
    }
}
