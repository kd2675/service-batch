package com.service.batch.cron.writer;

import com.service.batch.database.crawling.entity.MattermostSentEntity;
import com.service.batch.database.crawling.repository.MattermostSentREP;
import com.service.batch.hotdeal.HotdealSettings;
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
        when(messages.send("keyword", "private")).thenReturn(ResponseEntity.ok(response));
        tx.executeWithoutResult(status -> {
            String id = outbox.enqueue("private", "hotdeal-feed-dm", "keyword");
            reserve(jdbc, id, 1, "private", 5);
        });
        outbox.sendNext();
        verify(messages).send("keyword", "private");
        verifyNoInteractions(sent);
        assertThat(jdbc.queryForObject("SELECT state FROM MATTERMOST_OUTBOX WHERE channel_id='private'", String.class)).isEqualTo("SENT");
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
            String group = outbox.enqueue("public", "hotdeal-feed", "mixed");
            reserve(jdbc, group, 1, "public", 2);
            reserve(jdbc, group, 2, "public", 3);
            reserve(jdbc, outbox.enqueue("public", "hotdeal-feed", "too old"), 3, "public", 61);
            outbox.enqueue("public", "hotdeal-feed", "no reservation");
        });
        jdbc.update("UPDATE HOTDEAL_ITEM SET is_expired=TRUE WHERE id=2");
        outbox.sendNext();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM MATTERMOST_OUTBOX WHERE state='REVIEW'", Integer.class)).isEqualTo(3);
        verifyNoInteractions(messages, sent);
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
