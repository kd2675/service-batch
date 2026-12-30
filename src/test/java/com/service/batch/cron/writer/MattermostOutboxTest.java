package com.service.batch.cron.writer;

import com.service.batch.database.crawling.entity.MattermostSentEntity;
import com.service.batch.database.crawling.repository.MattermostSentREP;
import com.service.batch.hotdeal.HotdealSettings;
import com.service.batch.hotdeal.HotdealDigest;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import com.service.batch.utils.MattermostUtil;
import com.service.batch.utils.vo.MattermostPostVO;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.UUID;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class MattermostOutboxTest {
    @org.springframework.scheduling.annotation.EnableScheduling
    static class Schedule {}

    @Test
    void startsOnlyForExplicitChannelOrGlobalConfiguration() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:condition-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/mattermost_outbox.sql")).execute(db);
        var manager = mock(JpaTransactionManager.class);
        when(manager.getDataSource()).thenReturn(db);
        var runner = new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(Schedule.class, MattermostOutbox.class)
                .withBean("crawlingTransactionManager", JpaTransactionManager.class, () -> manager)
                .withBean(MattermostUtil.class, () -> mock(MattermostUtil.class))
                .withBean(MattermostSentREP.class, () -> mock(MattermostSentREP.class))
                .withBean(HotdealSettings.class, HotdealSettings::new);
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(MattermostOutbox.class));
        runner.withPropertyValues("batch.hotdeal.channel-enabled=true").run(ctx ->
                assertThat(ctx).doesNotHaveBean(MattermostOutbox.class));
        runner.withPropertyValues("batch.hotdeal.enabled=true", "batch.hotdeal.dm-enabled=true").run(ctx ->
                assertThat(ctx.getBean(MattermostOutbox.class).isShared()).isFalse());
        runner.withPropertyValues("batch.hotdeal.enabled=true", "batch.hotdeal.channel-enabled=true").run(ctx -> {
            assertThat(ctx.getBean(MattermostOutbox.class).isShared()).isFalse();
            assertThat(ctx.getBean(MattermostOutbox.class).health().getStatus().getCode()).isEqualTo("UP");
        });
        runner.withPropertyValues("batch.dispatch.enabled=true").run(ctx ->
                assertThat(ctx.getBean(MattermostOutbox.class).isShared()).isTrue());
    }

    @Test
    void holdsPausedAndExpiredHotdealsAndNeverMarksADmForChannelCleanup() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:hotdeal-outbox-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/mattermost_outbox.sql"),
                new ClassPathResource("db/ddl/hotdeal_collection.sql")).execute(db);
        var jdbc = new JdbcTemplate(db);
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(db);
        var tx = new TransactionTemplate(manager);
        var messages = mock(MattermostUtil.class);
        var sent = mock(MattermostSentREP.class);
        var settings = new HotdealSettings();
        var outbox = new MattermostOutbox(db, manager, messages, sent);
        outbox.setHotdealSettings(settings);
        tx.executeWithoutResult(status -> outbox.enqueue("public", "hotdeal-feed", "paused"));
        outbox.sendNext();
        settings.setEnabled(true);
        settings.setChannelEnabled(true);
        settings.setDmEnabled(true);
        tx.executeWithoutResult(status -> {
            outbox.enqueue("public", "hotdeal-feed", "expired");
            outbox.enqueue("public", "hotdeal-fallback", "fallback");
            outbox.enqueue("public", "hotdeal", "legacy");
        });
        jdbc.update("UPDATE MATTERMOST_OUTBOX SET created_at=TIMESTAMPADD(MINUTE,-20,CURRENT_TIMESTAMP) WHERE message='expired'");
        outbox.sendNext();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM MATTERMOST_OUTBOX WHERE state='REVIEW'", Integer.class)).isEqualTo(4);
        verifyNoInteractions(messages);
        MattermostPostVO response = mock(MattermostPostVO.class);
        when(response.getId()).thenReturn("id");
        String target = MemberEnum.values()[0].getDirectChannelId();
        when(messages.sendHotdealDirect("keyword", target)).thenReturn(ResponseEntity.status(201).body(response));
        tx.executeWithoutResult(status -> {
            String id = outbox.enqueueHotdealDm(target, false, "keyword");
            reserve(jdbc, id, 1, target, 5);
        });
        outbox.sendNext();
        verify(messages).sendHotdealDirect("keyword", target);
        verifyNoInteractions(sent);
        assertThat(jdbc.queryForObject("SELECT state FROM MATTERMOST_OUTBOX WHERE channel_id=?", String.class, target)).isEqualTo("SENT");
    }

    @Test
    void rechecksTheWholeMessageWhenAnItemExpiresAfterQueueing() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:recheck-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/mattermost_outbox.sql"),
                new ClassPathResource("db/ddl/hotdeal_collection.sql")).execute(db);
        var jdbc = new JdbcTemplate(db);
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(db);
        var messages = mock(MattermostUtil.class);
        var sent = mock(MattermostSentREP.class);
        var outbox = new MattermostOutbox(db, manager, messages, sent);
        var settings = new HotdealSettings();
        settings.setEnabled(true);
        settings.setChannelEnabled(true);
        outbox.setHotdealSettings(settings);
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            LocalDateTime now = LocalDateTime.now();
            String group = outbox.enqueueDigest(now, false, "mixed");
            reserve(jdbc, group, 1, HotdealDigest.CHANNEL, 2);
            reserve(jdbc, group, 2, HotdealDigest.CHANNEL, 3);
            reserve(jdbc, outbox.enqueueDigest(now.minusMinutes(30), false, "too old"), 3, HotdealDigest.CHANNEL, 61);
            outbox.enqueueDigest(now.minusMinutes(60), false, "no reservation");
            reserve(jdbc, outbox.enqueueDigest(now.minusMinutes(10), false, "stale digest"), 4, HotdealDigest.CHANNEL, 12);
        });
        jdbc.update("UPDATE MATTERMOST_OUTBOX SET created_at=TIMESTAMPADD(MINUTE,-10,CURRENT_TIMESTAMP) WHERE message='stale digest'");
        jdbc.update("UPDATE HOTDEAL_ITEM SET first_seen_at=TIMESTAMPADD(HOUR,-25,CURRENT_TIMESTAMP) WHERE id=3");
        jdbc.update("UPDATE HOTDEAL_ITEM SET is_expired=TRUE WHERE id=2");
        outbox.sendNext();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM MATTERMOST_OUTBOX WHERE state='REVIEW'", Integer.class)).isEqualTo(4);
        verifyNoInteractions(messages, sent);
    }

    @Test
    void channelOnlyDeliveryIgnoresUnrelatedQueuesLeasesAndMisroutedDigests() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:isolated-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/mattermost_outbox.sql"),
                new ClassPathResource("db/ddl/hotdeal_collection.sql")).execute(db);
        var jdbc = new JdbcTemplate(db);
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(db);
        var messages = mock(MattermostUtil.class);
        var history = mock(MattermostSentREP.class);
        var outbox = new MattermostOutbox(db, manager, messages, history);
        var settings = new HotdealSettings();
        settings.setEnabled(true);
        settings.setChannelEnabled(true);
        outbox.setHotdealSettings(settings);
        var tx = new TransactionTemplate(manager);
        tx.executeWithoutResult(status -> {
            for (int i = 0; i < 6; i++) outbox.enqueue("other", "news", "news" + i);
            outbox.enqueue("private", "hotdeal-feed-dm", "keyword");
            outbox.enqueue("old", "hotdeal", "legacy");
            outbox.enqueue("other", "coin", "in flight");
        });
        jdbc.update("UPDATE MATTERMOST_OUTBOX SET state='SENDING', lease_until=TIMESTAMPADD(HOUR,-1,CURRENT_TIMESTAMP) WHERE category='coin'");
        org.springframework.test.util.ReflectionTestUtils.setField(outbox, "shared", false);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> outbox.enqueue("other","news","x")))
                .isInstanceOf(IllegalStateException.class);
        LocalDateTime now = LocalDateTime.now();
        tx.executeWithoutResult(status -> {
            reserve(jdbc, outbox.enqueueDigest(now.minusMinutes(30), false, "misrouted"), 1, "other", 2);
            reserve(jdbc, outbox.enqueueDigest(now, false, "digest"), 2, HotdealDigest.CHANNEL, 1);
        });
        jdbc.update("UPDATE MATTERMOST_OUTBOX SET channel_id='other' WHERE message='misrouted'");
        MattermostPostVO response = mock(MattermostPostVO.class);
        when(response.getId()).thenReturn("confirmed");
        when(messages.sendHotdealChannel("digest")).thenReturn(ResponseEntity.status(201).body(response));
        outbox.sendNext();
        outbox.sendNext();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM MATTERMOST_OUTBOX WHERE state='QUEUED'", Integer.class)).isEqualTo(8);
        assertThat(jdbc.queryForObject("SELECT state FROM MATTERMOST_OUTBOX WHERE category='coin'", String.class)).isEqualTo("SENDING");
        assertThat(jdbc.queryForObject("SELECT state FROM MATTERMOST_OUTBOX WHERE message='misrouted'", String.class)).isEqualTo("REVIEW");
        assertThat(jdbc.queryForObject("SELECT post_id FROM MATTERMOST_OUTBOX WHERE state='SENT'", String.class)).isEqualTo("confirmed");
        verify(messages).sendHotdealChannel("digest");
        verifyNoMoreInteractions(messages);
        verifyNoInteractions(history);
    }

    @Test
    void confirmedDigestReportsOnlyOneAggregateAndDelayEvenWhenPolledAgain() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:metrics-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/mattermost_outbox.sql"),
                new ClassPathResource("db/ddl/hotdeal_collection.sql")).execute(db);
        var jdbc = new JdbcTemplate(db);
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(db);
        var api = mock(MattermostUtil.class);
        var outbox = new MattermostOutbox(db, manager, api, mock(MattermostSentREP.class));
        var settings = new HotdealSettings();
        settings.setEnabled(true);
        settings.setChannelEnabled(true);
        outbox.setHotdealSettings(settings);
        var now = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
        String table = """
                | 상품 | 판매처 | 원장 API |
                |:---|:---|:---|
                | [상품](https://hotdealsheet.com/deal/1) | 쿠팡 | 핫딜시트 |
                """;
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            reserve(jdbc, outbox.enqueueDigest(now.minusMinutes(5), false, "rejected\n" + table),
                    1, HotdealDigest.CHANNEL, 1);
            reserve(jdbc, outbox.enqueueDigest(now, false, table), 2, HotdealDigest.CHANNEL, 1);
        });
        jdbc.update("UPDATE HOTDEAL_ITEM SET first_seen_at=? WHERE id=2", now.minusMinutes(3));
        var response = mock(MattermostPostVO.class);
        when(response.getId()).thenReturn("confirmed");
        when(api.sendHotdealChannel(table)).thenReturn(ResponseEntity.status(201).body(response));
        when(api.sendHotdealChannel("rejected\n" + table)).thenReturn(ResponseEntity.badRequest().build());
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("second.operations.batch");
        var captured = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        try {
            outbox.sendNext();
            outbox.sendNext();
            outbox.sendNext();
            var events = captured.list.stream().map(e -> e.getFormattedMessage()).toList();
            assertThat(events).filteredOn(s -> s.startsWith("event=hotdeal_links ")).containsExactly(
                    "event=hotdeal_links job=sendHotdealJob result=SENT shop=COUPANG items=1 direct=0");
            assertThat(events).filteredOn(s -> s.startsWith("event=hotdeal_delay ")).singleElement()
                    .satisfies(s -> assertThat(Long.parseLong(s.substring(s.indexOf("seconds=") + 8))).isGreaterThanOrEqualTo(180L));
            assertThat(jdbc.queryForList("SELECT state FROM MATTERMOST_OUTBOX", String.class))
                    .containsExactlyInAnyOrder("REVIEW", "SENT");
            verify(api).sendHotdealChannel(table);
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
    }

    @Test
    void isolatedDmOnlyWorkerIgnoresChannelAndGeneralWorkAndRejectsUnknownDestinations() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:dm-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/mattermost_outbox.sql"),
                new ClassPathResource("db/ddl/hotdeal_collection.sql")).execute(db);
        var jdbc = new JdbcTemplate(db);
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(db);
        var tx = new TransactionTemplate(manager);
        var api = mock(MattermostUtil.class);
        var outbox = new MattermostOutbox(db, manager, api, mock(MattermostSentREP.class));
        var settings = new HotdealSettings();
        settings.setEnabled(true);
        settings.setDmEnabled(true);
        settings.setPublishFallback(true);
        outbox.setHotdealSettings(settings);
        String dm = MemberEnum.values()[0].getDirectChannelId();
        tx.executeWithoutResult(status -> {
            outbox.enqueue("other", "news", "news");
            outbox.enqueueDigest(LocalDateTime.now(), false, "channel");
        });
        org.springframework.test.util.ReflectionTestUtils.setField(outbox, "shared", false);
        assertThatThrownBy(() -> outbox.enqueueHotdealDm("unknown", false, "x")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> outbox.enqueueHotdealDm(HotdealDigest.CHANNEL, false, "x"))
                .isInstanceOf(IllegalStateException.class);
        tx.executeWithoutResult(status -> reserve(jdbc, outbox.enqueueHotdealDm(dm, true, "dm"), 1, dm, 1));
        var response = mock(MattermostPostVO.class);
        when(response.getId()).thenReturn("confirmed");
        when(api.sendHotdealDirect("dm", dm)).thenReturn(ResponseEntity.status(201).body(response));
        outbox.sendNext();
        outbox.sendNext();
        verify(api).sendHotdealDirect("dm", dm);
        verifyNoMoreInteractions(api);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM MATTERMOST_OUTBOX WHERE state='QUEUED'", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM MATTERMOST_OUTBOX WHERE state='SENT'", Integer.class)).isOne();
    }

    private static void reserve(JdbcTemplate jdbc, String outbox, int item, String channel, int minutesAgo) {
        var now = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
        jdbc.update("""
                INSERT INTO HOTDEAL_ITEM(id, provider, external_key, source_site, title, link, currency, merchant,
                  category, posted_at, first_seen_at, last_seen_at, is_fallback, is_expired, channel_pending, dm_pending)
                VALUES (?, 'SHEET', ?, 'CLIEN', '상품', 'https://hotdealsheet.com/deal/1', 'KRW', '', '',
                  ?, ?, ?, FALSE, FALSE, FALSE, FALSE)
                """, item, "sample-" + item, now.minusMinutes(minutesAgo), now, now);
        jdbc.update("INSERT INTO HOTDEAL_DELIVERY(item_id,channel_id,outbox_id,created_at) VALUES (?,?,?,?)",
                item, channel, outbox, now);
    }

    @Test
    void sharesTheJpaChunkTransactionAndNeverReplaysAnAmbiguousDelivery() {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:outbox-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/mattermost_outbox.sql")).execute(database);
        var dataSource = new LazyConnectionDataSourceProxy(database);
        var factory = new LocalContainerEntityManagerFactoryBean();
        factory.setDataSource(dataSource);
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.setManagedTypes(PersistenceManagedTypes.of(MattermostSentEntity.class.getName()));
        factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "create-drop"));
        factory.afterPropertiesSet();
        try {
            // The isolated factory omits the application's Spring Data auditing listeners.
            JdbcTemplate dates = new JdbcTemplate(database);
            dates.execute("ALTER TABLE MATTERMOST_SENT ALTER COLUMN CREATE_DATE SET DEFAULT CURRENT_TIMESTAMP");
            dates.execute("ALTER TABLE MATTERMOST_SENT ALTER COLUMN UPDATE_DATE SET DEFAULT CURRENT_TIMESTAMP");
            var manager = new JpaTransactionManager(factory.getObject());
            var tx = new TransactionTemplate(manager);
            var entityManager = SharedEntityManagerCreator.createSharedEntityManager(factory.getObject());
            MattermostSentREP sent = new JpaRepositoryFactory(entityManager).getRepository(MattermostSentREP.class);
            MattermostUtil mattermost = mock(MattermostUtil.class);
            MattermostOutbox outbox = new MattermostOutbox(manager, mattermost, sent);
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);

            assertThatThrownBy(() -> outbox.enqueue("channel", "news", "outside chunk"))
                    .isInstanceOf(IllegalStateException.class);
            tx.executeWithoutResult(status -> {
                outbox.enqueue("channel", "news", "rolled back");
                status.setRollbackOnly();
            });
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM MATTERMOST_OUTBOX", Integer.class)).isZero();

            tx.executeWithoutResult(status -> outbox.enqueue("channel", "news", "committed"));
            MattermostPostVO response = mock(MattermostPostVO.class);
            when(response.getId()).thenReturn("post-1");
            when(mattermost.send("committed", "channel")).thenReturn(ResponseEntity.ok(response));
            outbox.sendNext();
            outbox.sendNext();
            verify(mattermost).send("committed", "channel");
            assertThat(jdbc.queryForObject("SELECT state FROM MATTERMOST_OUTBOX WHERE message = 'committed'", String.class))
                    .isEqualTo("SENT");
            assertThat(sent.findAll()).extracting(MattermostSentEntity::getSentId).containsExactly("post-1");

            tx.executeWithoutResult(status -> outbox.enqueue("channel", "news", "uncertain"));
            when(mattermost.send("uncertain", "channel")).thenThrow(new IllegalStateException("response lost"));
            outbox.sendNext();
            outbox.sendNext();
            verify(mattermost).send("uncertain", "channel");
            assertThat(jdbc.queryForObject("SELECT state FROM MATTERMOST_OUTBOX WHERE message = 'uncertain'", String.class))
                    .isEqualTo("REVIEW");
        } finally {
            factory.destroy();
        }
    }
}
