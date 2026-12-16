package com.service.batch;

import com.service.batch.cron.writer.NewsWriter;
import com.service.batch.database.batch.MySqlNamedLock;
import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.database.crawling.repository.MusicREP;
import com.service.batch.database.crawling.repository.NewsREP;
import com.service.batch.service.webhook.api.biz.MusicSVCImpl;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.utils.MattermostUtil;
import org.springframework.http.ResponseEntity;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.configuration.JobRegistry;
import org.springframework.batch.core.scope.context.JobSynchronizationManager;
import org.springframework.batch.core.scope.context.StepSynchronizationManager;
import org.springframework.batch.core.job.SimpleJob;
import org.springframework.batch.item.Chunk;
import org.springframework.batch.item.ItemWriter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.cloud.loadbalancer.cache.LoadBalancerCacheManager;
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@ActiveProfiles("test")
@SpringBootTest(properties = {"batch.dispatch.enabled=false", "news.search.enabled=false"})
@Import(ServiceBatchApplicationTest.LocalSchemas.class)
class ServiceBatchApplicationTest {
    @Autowired
    private ApplicationContext context;
    @Autowired
    private JobRegistry jobs;
    @Autowired
    private NewsREP news;
    @Autowired
    @Qualifier(NewsWriter.NEW_ARTICLE_WRITER)
    private ItemWriter<NewsEntity> articles;
    @Autowired
    @Qualifier("crawlingTransactionManager")
    private PlatformTransactionManager crawlingTransaction;
    @MockBean
    private MySqlNamedLock namedLock;

    @DynamicPropertySource
    static void localDataSources(DynamicPropertyRegistry properties) {
        String namespace = "service-batch-context-" + UUID.randomUUID();
        for (String database : List.of("batch", "crawling", "log", "pub")) {
            String url = "jdbc:h2:mem:" + namespace + "-" + database + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
            for (String role : List.of("master", "slave1")) {
                String prefix = "database.datasource." + database + "." + role;
                properties.add(prefix + ".url", () -> url);
                properties.add(prefix + ".username", () -> "sa");
                properties.add(prefix + ".password", () -> "");
                properties.add(prefix + ".driver-class-name", () -> "org.h2.Driver");
                properties.add(prefix + ".configure.maximum-pool-size", () -> 2);
            }
        }
    }

    @Test
    void musicSearchAndPlaybackUseTheSamePersistedId() {
        var repo = context.getBean(MusicREP.class);
        var messages = mock(MattermostUtil.class);
        var service = new MusicSVCImpl(null, messages,
                (type, query, page, size) -> ResponseEntity.ok("""
                        {"list":[{"track_id":456,"track_title":"곡명","artists":[{"artist_nm":"가수"}]}]}
                        """),
                query -> ResponseEntity.ok("""
                        {"videoRenderer":{"videoId":"abcdefghijk"}}
                        """), repo);
        var search = new WebhookDTO();
        search.setText("$음악검색 가수 곡명");
        service.musicSearch(search);
        var saved = repo.findBySlctAndNoInOrderByIdAsc("b", List.of(456L));
        assertThat(saved).hasSize(1);
        var play = new WebhookDTO();
        play.setText("$음악재생 " + saved.getFirst().getId());
        service.musicPlay(play);
        String link = "https://www.youtube.com/watch?v=abcdefghijk";
        verify(messages).sendWebhookChannel(link, play);
        service.musicSearch(search);
        var rows = repo.findBySlctAndNoInOrderByIdAsc("b", List.of(456L));
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().getId()).isEqualTo(saved.getFirst().getId());
        assertThat(rows.getFirst().getYoutubeLink()).isEqualTo(link);
    }

    @Test
    void keepsLoadBalancingAvailableWithoutACache() {
        assertThat(context.getBeanNamesForType(LoadBalancerClientFactory.class)).isNotEmpty();
        assertThat(context.getBeanNamesForType(LoadBalancerCacheManager.class)).isEmpty();
    }

    @Test
    void registersIndependentNewsCollectionJobs() throws Exception {
        JobSynchronizationManager.register(new JobExecution(1L));
        try {
            assertThat(((SimpleJob) jobs.getJob("insNewsJob")).getStepNames()).containsExactly("insNewsStep");
            assertThat(((SimpleJob) jobs.getJob("insRssNewsJob")).getStepNames()).containsExactly("insRssNewsStep");
        } finally {
            JobSynchronizationManager.release();
        }
    }

    @Test
    void insertWriterKeepsAnExistingArticleAndInsertsNewLinksOnce() throws Exception {
        NewsEntity existing = news.saveAndFlush(article("https://news.test/old", "original"));
        NewsEntity duplicate = article(existing.getLink(), "other provider");
        NewsEntity fresh = article("https://news.test/new", "fresh");
        StepSynchronizationManager.register(new StepExecution("insRssNewsStep", new JobExecution(2L)));
        try {
            new TransactionTemplate(crawlingTransaction).executeWithoutResult(
                    status -> assertDoesNotThrow(() -> articles.write(new Chunk<>(List.of(duplicate, fresh, fresh)))));
        } finally {
            StepSynchronizationManager.release();
        }

        LocalDateTime publication = existing.getPubDate();
        assertThat(news.headlines(publication, publication.plusHours(1))).hasSize(2);
        assertThat(news.headlines(publication.minusHours(1), publication)).isEmpty();
        assertThat(news.findAll()).extracting(NewsEntity::getTitle).containsExactlyInAnyOrder("original", "fresh");
        verify(namedLock).holdUntilTransactionCompletes("service-batch:news-insert");
    }

    private static NewsEntity article(String link, String title) {
        return NewsEntity.builder().link(link).title(title).content(title)
                .pubDate(LocalDateTime.of(2026, 12, 3, 14, 0)).build();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class LocalSchemas {
        @Bean
        static BeanPostProcessor createIsolatedJpaSchemas() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessBeforeInitialization(Object bean, String beanName) {
                    if (bean instanceof LocalContainerEntityManagerFactoryBean factory) {
                        factory.getJpaPropertyMap().put("hibernate.hbm2ddl.auto", "create-drop");
                    }
                    return bean;
                }
            };
        }
    }

    @Test
    void createsResetPointTable() {
        var dataSource = context.getBean("batchMasterDatasource", javax.sql.DataSource.class);
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        assertThat(jdbc.queryForList("SELECT point_explain FROM RESET_POINT WHERE 1=0")).isEmpty();
    }
}
