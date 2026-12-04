package com.service.batch.cron.step;

import com.service.batch.cron.common.BasicProcessor;
import com.service.batch.database.batch.MySqlNamedLock;
import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.service.news.api.vo.RssNewsItemVO;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobInstance;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.item.ItemStreamReader;
import org.springframework.batch.support.transaction.ResourcelessTransactionManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NewsStepRetryTest {
    @Test
    @SuppressWarnings("unchecked")
    void restartsOnlyTheFailedRssChunkAfterLockContention() throws Exception {
        var loader = (ItemStreamReader<RssNewsItemVO>) mock(ItemStreamReader.class);
        var processor = (BasicProcessor<RssNewsItemVO, NewsEntity>) mock(BasicProcessor.class);
        var item = mock(RssNewsItemVO.class);
        when(loader.read()).thenReturn(item, (RssNewsItemVO) null);
        when(processor.process(item)).thenReturn(new NewsEntity());

        var dataSource = mock(DataSource.class);
        var connection = mock(Connection.class);
        var acquire = mock(PreparedStatement.class);
        var release = mock(PreparedStatement.class);
        var busy = lockResult(0);
        var acquired = lockResult(1);
        var released = lockResult(1);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 5)")).thenReturn(acquire);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(release);
        when(acquire.executeQuery()).thenReturn(busy, acquired);
        when(release.executeQuery()).thenReturn(released);

        var lock = new MySqlNamedLock(dataSource);
        var writes = new AtomicInteger();
        var step = new NewsStep().insRssNewsStep(mock(JobRepository.class), new ResourcelessTransactionManager(),
                loader, processor, chunk -> {
                    lock.holdUntilTransactionCompletes("service-batch:news-insert");
                    writes.addAndGet(chunk.size());
                });
        var job = new JobExecution(new JobInstance(1L, "insRssNewsJob"), 1L, new JobParameters());
        var execution = new StepExecution(step.getName(), job, 1L);

        step.execute(execution);

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(writes.get()).isEqualTo(1);
        verify(acquire, times(2)).executeQuery();
        verify(release).executeQuery();
    }

    private static ResultSet lockResult(int value) throws Exception {
        var result = mock(ResultSet.class);
        when(result.next()).thenReturn(true);
        when(result.getInt(1)).thenReturn(value);
        return result;
    }
}
