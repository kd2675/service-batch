package com.service.batch.cron.writer;

import com.service.batch.database.crawling.entity.MattermostSentEntity;
import com.service.batch.database.crawling.repository.MattermostSentREP;
import com.service.batch.utils.MattermostResetBlockedException;
import com.service.batch.utils.MattermostUtil;
import com.service.batch.utils.vo.MattermostPostVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Objects;
import java.util.UUID;

@Slf4j
@Component
@ConditionalOnProperty(name = "batch.dispatch.enabled", havingValue = "true")
class MattermostOutbox implements HealthIndicator {
    private final DataSource transactionalDataSource;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final MattermostUtil mattermost;
    private final MattermostSentREP sent;

    @Autowired
    MattermostOutbox(@Qualifier("crawlingTransactionManager") PlatformTransactionManager transactionManager,
                     MattermostUtil mattermost, MattermostSentREP sent) {
        this(Objects.requireNonNull(((JpaTransactionManager) transactionManager).getDataSource()),
                transactionManager, mattermost, sent);
    }

    MattermostOutbox(DataSource transactionalDataSource, PlatformTransactionManager transactionManager,
                     MattermostUtil mattermost, MattermostSentREP sent) {
        this.transactionalDataSource = transactionalDataSource;
        this.jdbc = new JdbcTemplate(transactionalDataSource);
        this.jdbc.setQueryTimeout(5);
        this.transaction = new TransactionTemplate(transactionManager);
        this.mattermost = mattermost;
        this.sent = sent;
    }

    void enqueue(String channel, String category, String message) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(transactionalDataSource)) {
            throw new IllegalStateException("Mattermost outbox must use the batch chunk transaction");
        }
        jdbc.update("""
                INSERT INTO MATTERMOST_OUTBOX (id, channel_id, category, message, state, not_before, created_at)
                VALUES (?, ?, ?, ?, 'QUEUED', CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                """, UUID.randomUUID().toString(), channel, category, message);
    }

    @Scheduled(fixedDelayString = "${batch.dispatch.mattermost-poll-ms:2000}")
    void sendNext() {
        int expired = jdbc.update("""
                UPDATE MATTERMOST_OUTBOX SET state = 'REVIEW', lease_until = NULL
                WHERE state = 'SENDING' AND lease_until < CURRENT_TIMESTAMP(6)
                """);
        if (expired > 0) {
            log.warn("{} Mattermost deliveries need review after interruption", expired);
        }
        jdbc.query("""
                SELECT id, channel_id, category, message FROM MATTERMOST_OUTBOX
                WHERE state = 'QUEUED' AND not_before <= CURRENT_TIMESTAMP(6) ORDER BY not_before, created_at, id LIMIT 4
                """, (row, index) -> new Delivery(row.getString("id"), row.getString("channel_id"),
                row.getString("category"), row.getString("message"))).stream().filter(this::claim).findFirst().ifPresent(this::send);
    }

    @Override
    public Health health() {
        try {
            jdbc.queryForList("SELECT id FROM MATTERMOST_OUTBOX LIMIT 1", String.class);
            return Health.up().build();
        } catch (org.springframework.dao.DataAccessException e) {
            return Health.down().build();
        }
    }

    private boolean claim(Delivery delivery) {
        return jdbc.update("""
                UPDATE MATTERMOST_OUTBOX SET state = 'SENDING', lease_until = TIMESTAMPADD(SECOND, 120, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND state = 'QUEUED' AND not_before <= CURRENT_TIMESTAMP(6)
                """, delivery.id()) == 1;
    }

    private void send(Delivery delivery) {
        try {
            String postId = confirmedPostId(mattermost.send(delivery.message(), delivery.channel()));
            transaction.executeWithoutResult(status -> {
                int updated = jdbc.update("""
                        UPDATE MATTERMOST_OUTBOX SET state = 'SENT', post_id = ?, lease_until = NULL
                        WHERE id = ? AND state IN ('SENDING', 'REVIEW')
                        """, postId, delivery.id());
                if (updated != 1) {
                    throw new IllegalStateException("Mattermost delivery state changed before it could be confirmed");
                }
                sent.save(MattermostSentEntity.builder().sentId(postId).category(delivery.category()).build());
            });
        } catch (MattermostResetBlockedException paused) {
            jdbc.update("""
                    UPDATE MATTERMOST_OUTBOX SET state = 'QUEUED', lease_until = NULL,
                        not_before = TIMESTAMPADD(SECOND, 15, CURRENT_TIMESTAMP(6))
                    WHERE id = ? AND state = 'SENDING'
                    """, delivery.id());
        } catch (RuntimeException failure) {
            log.error("Mattermost delivery needs review: outboxId={}", delivery.id(), failure);
            jdbc.update("UPDATE MATTERMOST_OUTBOX SET state = 'REVIEW', lease_until = NULL WHERE id = ? AND state = 'SENDING'",
                    delivery.id());
        }
    }

    static String confirmedPostId(ResponseEntity<MattermostPostVO> response) {
        if (response == null || !response.getStatusCode().is2xxSuccessful() || response.getBody() == null
                || response.getBody().getId() == null || response.getBody().getId().isBlank()) {
            throw new IllegalStateException("Mattermost did not confirm that the post was created");
        }
        return response.getBody().getId();
    }

    private record Delivery(String id, String channel, String category, String message) {}
}
