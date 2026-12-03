package com.service.batch.cron.writer;

import com.service.batch.database.crawling.entity.MattermostSentEntity;
import com.service.batch.database.crawling.repository.MattermostSentREP;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class MattermostOutboxTest {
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
