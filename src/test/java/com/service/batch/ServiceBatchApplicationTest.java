package com.service.batch;

import com.service.batch.api.batch.act.BatchApiController;
import com.service.batch.cron.step.NewsStep;
import com.service.batch.cron.writer.NewsWriter;
import com.service.batch.hotdeal.HotdealClient;
import com.service.batch.hotdeal.HotdealSettings;
import com.service.batch.database.batch.MySqlNamedLock;
import com.service.batch.database.crawling.repository.HotdealAlimEntityREP;
import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.database.crawling.repository.MusicREP;
import com.service.batch.database.crawling.repository.NewsREP;
import com.service.batch.service.webhook.api.biz.MusicSVCImpl;
import com.service.batch.service.webhook.api.biz.WebhookCMD;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import com.service.batch.utils.MattermostUtil;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobInstance;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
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
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
    @MockBean
    private HotdealClient hotdealClient;
    @MockBean
    private MattermostUtil webhookMessages;

    @Test
    void hotdealRulesAreOwnedByTheWebhookAuthorAndCommitBeforeReplying() throws Exception {
        var settings = context.getBean(HotdealSettings.class);
        var rules = context.getBean(HotdealAlimEntityREP.class);
        var commands = context.getBean(WebhookCMD.class);
        var first = MemberEnum.YONG;
        var second = MemberEnum.WOO;
        var replies = new java.util.ArrayList<String>();
        doAnswer(call -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            replies.add(call.getArgument(0, String.class));
            return null;
        }).when(webhookMessages).sendWebhookDirect(any(), any());
        doAnswer(call -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return null;
        }).when(namedLock).holdUntilTransactionCompletes(any());
        java.util.function.BiFunction<MemberEnum, String, String> ask = (author, text) -> {
            var request = new WebhookDTO();
            request.setUserId(author.getUserTokenId());
            request.setUserName(second.getUserId());
            request.setText(text);
            int before = replies.size();
            commands.cmdCall(request);
            assertThat(replies).hasSize(before + 1);
            return replies.getLast();
        };
        settings.setEnabled(true);
        try {
            assertThat(ask.apply(first, "$hi SSD, 뽐뿌 " + second.getTarget())).contains("본인");
            assertThat(ask.apply(first, "$hi SSD, 뽐뿌 " + first.getTarget())).contains("등록 완료", "자동 DM은 꺼져");
            assertThat(ask.apply(first, "$핫딜등록 뽐뿌,ssd")).contains("이미 등록");
            var saved = rules.findByTargetAndSendYn(first.getTarget(), "n");
            assertThat(saved).hasSize(1);
            long id = saved.getFirst().getId();
            assertThat(ask.apply(second, "$hl " + first.getTarget())).contains("본인").doesNotContain("SSD");
            assertThat(ask.apply(second, "$hd " + id)).contains("찾을 수 없습니다").doesNotContain("SSD");
            assertThat(ask.apply(first, "$핫딜목록")).contains("SSD", "1/10", Long.toString(id));
            for (int i = 1; i < 10; i++) assertThat(ask.apply(first, "$핫딜알림 상품 " + i)).contains("등록 완료");
            assertThat(ask.apply(first, "$hi 초과")).contains("최대 10개");
            assertThat(ask.apply(first, "$hi SSD,뽐뿌")).contains("이미 등록");
            assertThat(ask.apply(first, "$핫딜해제 " + id)).contains("해제했습니다");
            assertThat(ask.apply(first, "$hd " + id)).contains("찾을 수 없습니다");
            assertThat(rules.findById(id).orElseThrow().getSendYn()).isEqualTo("y");
            assertThat(ask.apply(first, "$hl")).contains("9/10").doesNotContain("SSD");
            assertThat(ask.apply(first, "$핫딜알림 재등록")).contains("등록 완료");
            verify(namedLock, org.mockito.Mockito.atLeastOnce()).holdUntilTransactionCompletes("service-batch:hotdeal-rule:" + first.getId());
            org.mockito.Mockito.verify(webhookMessages, org.mockito.Mockito.never()).sendWebhookChannel(any(), any());
            org.mockito.Mockito.verifyNoInteractions(hotdealClient);
        } finally {
            settings.setEnabled(false);
        }
    }

    @Test
    void hotdealJobsUseIsolatedSnapshotsWithoutNetworkTransactionsOrShadowDeliveries() throws Exception {
        var settings = context.getBean(HotdealSettings.class);
        var metadata = context.getBean("batchMasterDatasource", javax.sql.DataSource.class);
        var crawling = context.getBean("crawlingMasterDatasource", javax.sql.DataSource.class);
        for (var database : List.of(metadata, crawling)) {
            try (var connection = database.getConnection()) {
                assertThat(connection.getMetaData().getURL()).startsWith("jdbc:h2:mem:service-batch-context-");
            }
        }
        new ResourceDatabasePopulator(new ClassPathResource("org/springframework/batch/core/schema-drop-h2.sql"),
                new ClassPathResource("org/springframework/batch/core/schema-h2.sql")).execute(metadata);
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/hotdeal_collection.sql")).execute(crawling);
        var jdbc = new JdbcTemplate(crawling);
        var launcher = context.getBean(JobLauncher.class);
        assertThat(settings.isEnabled()).isFalse();
        var params = new JobParametersBuilder().addLong("slot", 1L).toJobParameters();
        assertThat(launcher.run(jobs.getJob("insHotdealJob"), params).getStatus()).isEqualTo(BatchStatus.COMPLETED);
        org.mockito.Mockito.verifyNoInteractions(hotdealClient);
        var next = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            java.net.URI url = call.getArgument(0);
            String body = switch (url.getPath()) {
                case "/api/deals" -> """
                        {"deals":[{"sourceSlug":"clien","sourceIsActive":true,"slug":"sample-clien-%d",
                         "title":"테스트","price":null,"shippingFee":0,"currency":"KRW","postedAt":%d}]}
                        """.formatted(next.incrementAndGet(), System.currentTimeMillis());
                case "/status.json" -> """
                        {"ok":true,"checkedAt":"%s","stale":[],"sources":[]}
                        """.formatted(java.time.Instant.now());
                default -> throw new AssertionError("Unexpected hotdeal URL");
            };
            return new HotdealClient.Reply(200, body.getBytes(java.nio.charset.StandardCharsets.UTF_8), null, null);
        }).when(hotdealClient).get(any(), any());
        boolean originalUju = settings.isUjuEnabled();
        settings.setUjuEnabled(false);
        settings.setEnabled(true);
        try {
            for (long run = 2; run < 4; run++) {
                jdbc.update("UPDATE HOTDEAL_SOURCE_STATE SET next_attempt_at=NULL WHERE feed='SHEET'");
                var execution = launcher.run(jobs.getJob("insHotdealJob"),
                        new JobParametersBuilder().addLong("slot", run).toJobParameters());
                assertThat(execution.getStatus()).describedAs(execution.getAllFailureExceptions().toString()).isEqualTo(BatchStatus.COMPLETED);
                assertThat(execution.getStepExecutions()).singleElement().satisfies(step -> assertThat(step.getWriteCount()).isOne());
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM HOTDEAL_ITEM", Integer.class)).isEqualTo(2);
            assertThat(launcher.run(jobs.getJob("sendHotdealJob"), params).getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM HOTDEAL_DELIVERY", Integer.class)).isZero();
            jdbc.update("UPDATE HOTDEAL_ITEM SET last_seen_at=TIMESTAMPADD(DAY,-16,CURRENT_TIMESTAMP)");
            assertThat(launcher.run(jobs.getJob("delHotdealJob"), params).getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM HOTDEAL_ITEM", Integer.class)).isZero();
        } finally {
            settings.setEnabled(false);
            settings.setUjuEnabled(originalUju);
        }
    }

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
            assertThat(((SimpleJob) jobs.getJob("archiveNewsJob")).getStepNames())
                    .containsExactly("saveOldNewsAndDelAllNewsStep");
            assertThat(((SimpleJob) jobs.getJob("delNewsJob")).getStepNames())
                    .containsExactly("sentNewsStep");
            assertThat(((SimpleJob) jobs.getJob("insNewsJob")).getStepNames()).containsExactly("insNewsStep");
            assertThat(((SimpleJob) jobs.getJob("insRssNewsJob")).getStepNames()).containsExactly("insRssNewsStep");
        } finally {
            JobSynchronizationManager.release();
        }
    }

    @Test
    void archivesInShortTransactionsAndResumesAfterCopyRollback() throws Exception {
        var jdbc = new JdbcTemplate(context.getBean("crawlingMasterDatasource", javax.sql.DataSource.class));
        var cutoff = LocalDateTime.now(ZoneId.of("Asia/Seoul")).minusDays(3).withNano(0);
        news.deleteAllInBatch();
        try {
            // Same publication time across pages, different IDs. A newer row must stay in NEWS.
            jdbc.update("""
                    INSERT INTO NEWS(title,content,link,pubDate,create_date,update_date,sendYn,visitCnt,commentCnt)
                    SELECT CONCAT('article-', X), 'content', CONCAT('link-', X), ?, ?, ?, 'y', 10, 20
                    FROM SYSTEM_RANGE(1, 2147)
                    """, cutoff.minusMinutes(1), cutoff, cutoff);
            jdbc.update("""
                    INSERT INTO NEWS(title,content,link,pubDate,create_date,update_date)
                    VALUES ('keep','content','keep',?,?,?)
                    """, cutoff.plusMinutes(1), cutoff, cutoff);
            var faulty = mock(NewsREP.class, delegatesTo(news));
            // Commit the first 250. Fail after executing the second DELETE to test both rollbacks.
            doAnswer(call -> news.deleteArchivedRows(call.getArgument(0)))
                    .doAnswer(call -> {
                        news.deleteArchivedRows(call.getArgument(0));
                        return 0;
                    }).when(faulty).deleteArchivedRows(anyList());
            var failed = runArchive(faulty);
            assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
            assertThat(failed.getFailureExceptions().getFirst()).hasMessageContaining("Archive delete count mismatch");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM OLD_NEWS", Long.class)).isEqualTo(250);
            assertThat(news.count()).isEqualTo(1898);

            var retry = mock(NewsREP.class, delegatesTo(news));
            var completed = runArchive(retry);
            verify(retry, times(8)).lockArchiveIds(any(), eq(250));
            verify(retry, times(8)).copyArchiveRows(anyList(), any());
            verify(retry, times(8)).deleteArchivedRows(anyList());
            assertThat(completed.getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(completed.getCommitCount()).isEqualTo(8);
            assertThat(completed.getReadCount()).isEqualTo(1897);
            assertThat(completed.getWriteCount()).isEqualTo(1897);
            assertThat(news.findAll()).extracting(NewsEntity::getTitle).containsExactly("keep");
            assertThat(runArchive(news).getWriteCount()).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM OLD_NEWS", Long.class)).isEqualTo(2147);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(DISTINCT link) FROM OLD_NEWS
                    WHERE sendYn = 'n' AND visitCnt=0 AND commentCnt=0 AND content='content'
                      AND create_date=update_date AND pubDate=?
                    """, Long.class, cutoff.minusMinutes(1))).isEqualTo(2147);
        } finally {
            jdbc.update("DELETE FROM NEWS");
            jdbc.update("DELETE FROM OLD_NEWS");
        }
    }

    @Test
    void exactLimitIsCompleteButOverflowIsReportedUntilNextRun() throws Exception {
        var jdbc = new JdbcTemplate(context.getBean("crawlingMasterDatasource", javax.sql.DataSource.class));
        // Use Spring Batch's actual metadata schema on the isolated H2 database. JPA-generated
        // legacy tables lack CREATE_TIME and incorrectly make JOB_NAME unique across runs.
        var metadata = context.getBean("batchMasterDatasource", javax.sql.DataSource.class);
        try (var connection = metadata.getConnection()) {
            assertThat(connection.getMetaData().getURL()).startsWith("jdbc:h2:mem:service-batch-context-");
        }
        new ResourceDatabasePopulator(
                new ClassPathResource("org/springframework/batch/core/schema-drop-h2.sql"),
                new ClassPathResource("org/springframework/batch/core/schema-h2.sql")).execute(metadata);
        var batch = new JdbcTemplate(metadata);
        var launcher = context.getBean(JobLauncher.class);
        var job = jobs.getJob("archiveNewsJob");
        var past = LocalDateTime.now(ZoneId.of("Asia/Seoul")).minusDays(4);
        news.deleteAllInBatch();
        try {
            for (int size : List.of(3000, 3001)) {
                jdbc.update("""
                        INSERT INTO NEWS(title,content,link,pubDate,create_date,update_date)
                        SELECT 'title', 'content', CONCAT('link-', X), ?, ?, ? FROM SYSTEM_RANGE(1, ?)
                        """, past, past, past, size);
                var execution = launcher.run(job, new JobParametersBuilder().addLong("size", (long) size).toJobParameters());
                assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
                String expected = size == 3000 ? "COMPLETED" : "BACKLOG";
                assertThat(execution.getExitStatus().getExitCode()).isEqualTo(expected);
                assertThat(batch.queryForObject("SELECT EXIT_CODE FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID=?",
                        String.class, execution.getId())).isEqualTo(expected);
                assertThat(execution.getStepExecutions()).singleElement()
                        .satisfies(step -> assertThat(step.getWriteCount()).isEqualTo(3000));
                assertThat(news.count()).isEqualTo(size - 3000);
                var resume = runArchive(news);
                assertThat(resume.getWriteCount()).isEqualTo(size - 3000);
                assertThat(resume.getExitStatus().getExitCode()).isEqualTo("COMPLETED");
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM OLD_NEWS", Long.class)).isEqualTo(6001);
        } finally {
            jdbc.update("DELETE FROM NEWS");
            jdbc.update("DELETE FROM OLD_NEWS");
        }
    }

    @Test
    void concurrentCollectionSurvivesArchiveOfAlreadyLockedIds() throws Exception {
        var jdbc = new JdbcTemplate(context.getBean("crawlingMasterDatasource", javax.sql.DataSource.class));
        var selected = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var paused = mock(NewsREP.class, delegatesTo(news));
        doAnswer(call -> {
            selected.countDown();
            if (!proceed.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out waiting for collector");
            return news.copyArchiveRows(call.getArgument(0), call.getArgument(1));
        }).when(paused).copyArchiveRows(anyList(), any());
        news.deleteAllInBatch();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var now = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
            news.saveAndFlush(NewsEntity.builder().link("old").title("old").content("old").pubDate(now.minusDays(4)).build());
            var archive = pool.submit(() -> runArchive(paused));
            try {
                assertThat(selected.await(5, TimeUnit.SECONDS)).isTrue();
                new TransactionTemplate(crawlingTransaction).executeWithoutResult(status -> {
                    assertThat(news.findExistingLinksForUpdate(List.of("fresh"))).isEmpty();
                    news.saveAndFlush(NewsEntity.builder().link("fresh").title("fresh").content("fresh").pubDate(now).build());
                });
            } finally {
                proceed.countDown();
            }
            assertThat(archive.get(5, TimeUnit.SECONDS).getStatus()).isEqualTo(BatchStatus.COMPLETED);
            assertThat(news.findAll()).extracting(NewsEntity::getLink).containsExactly("fresh");
            assertThat(jdbc.queryForList("SELECT link FROM OLD_NEWS", String.class)).containsExactly("old");
        } finally {
            jdbc.update("DELETE FROM NEWS");
            jdbc.update("DELETE FROM OLD_NEWS");
        }
    }

    private StepExecution runArchive(NewsREP repository) throws Exception {
        var step = new NewsStep().saveOldNewsAndDelAllNewsStep(mock(JobRepository.class), crawlingTransaction, repository);
        var job = new JobExecution(new JobInstance(1L, "archiveNewsJob"), 1L, new JobParameters());
        var execution = new StepExecution(step.getName(), job, 1L);
        step.execute(execution);
        return execution;
    }

    @Test
    void insertWriterKeepsAnExistingArticleAndInsertsNewLinksOnce() throws Exception {
        NewsEntity existing = news.saveAndFlush(article("https://news.test/old", "original"));
        NewsEntity duplicate = article(existing.getLink(), "other provider");
        NewsEntity fresh = article("https://news.test/new", "fresh");
        StepSynchronizationManager.register(new StepExecution("insRssNewsStep", new JobExecution(2L)));
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("second.operations.batch");
        var captured = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        try {
            new TransactionTemplate(crawlingTransaction).executeWithoutResult(status -> {
                assertDoesNotThrow(() -> articles.write(new Chunk<>(List.of(duplicate))));
                status.setRollbackOnly();
            });
            assertThat(captured.list).isEmpty();
            new TransactionTemplate(crawlingTransaction).executeWithoutResult(
                    status -> assertDoesNotThrow(() -> articles.write(new Chunk<>(List.of(duplicate, fresh, fresh)))));
            assertThat(captured.list).extracting(e -> e.getFormattedMessage())
                    .containsExactly("event=news_store job=insRssNewsJob result=COMMITTED observed=3 added=1");
        } finally {
            logger.detachAppender(captured);
            captured.stop();
            StepSynchronizationManager.release();
        }

        LocalDateTime publication = existing.getPubDate();
        assertThat(news.headlines(publication, publication.plusHours(1))).hasSize(2);
        assertThat(news.headlines(publication.minusHours(1), publication)).isEmpty();
        assertThat(news.findAll()).extracting(NewsEntity::getTitle).containsExactlyInAnyOrder("original", "fresh");
        verify(namedLock, times(2)).holdUntilTransactionCompletes("service-batch:news-insert");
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
    void retiredChannelResetIsRejectedBeforeDispatch() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(context.getBean(BatchApiController.class)).build();
        for (var endpoint : List.of("service", "serviceAsync", "execute", "executeAsync")) {
            mvc.perform(post("/service/batch/api/gateway/" + endpoint)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"reset\"}"))
                    .andExpect(status().isBadRequest());
        }
        org.mockito.Mockito.verifyNoInteractions(webhookMessages, namedLock);
    }
}
