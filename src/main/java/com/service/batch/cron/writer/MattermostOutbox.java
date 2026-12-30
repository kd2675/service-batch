package com.service.batch.cron.writer;

import com.service.batch.database.crawling.entity.MattermostSentEntity;
import com.service.batch.database.crawling.repository.MattermostSentREP;
import com.service.batch.hotdeal.HotdealDigest;
import com.service.batch.hotdeal.HotdealDm;
import com.service.batch.hotdeal.HotdealEvents;
import com.service.batch.hotdeal.HotdealSettings;
import com.service.batch.utils.MattermostResetBlockedException;
import com.service.batch.utils.MattermostUtil;
import com.service.batch.utils.vo.MattermostPostVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Objects;
import java.util.UUID;

@Slf4j
@Component
@ConditionalOnExpression("${batch.dispatch.enabled:false} or (${batch.hotdeal.enabled:false} and "
        + "(${batch.hotdeal.channel-enabled:false} or ${batch.hotdeal.dm-enabled:false}))")
public class MattermostOutbox implements HealthIndicator {
    private final DataSource transactionalDataSource;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final MattermostUtil mattermost;
    private final MattermostSentREP sent;
    private HotdealSettings hotdeal = new HotdealSettings();
    @Value("${batch.dispatch.enabled:false}")
    private boolean shared = true;

    public boolean isShared() {
        return shared;
    }

    @Autowired
    void setHotdealSettings(HotdealSettings hotdeal) {
        this.hotdeal = hotdeal;
    }

    @Autowired
    MattermostOutbox(@Qualifier("crawlingTransactionManager") PlatformTransactionManager transactionManager,
                     MattermostUtil mattermost, MattermostSentREP sent) {
        this(Objects.requireNonNull(((JpaTransactionManager) transactionManager).getDataSource()),
                transactionManager, mattermost, sent);
    }

    public MattermostOutbox(DataSource transactionalDataSource, PlatformTransactionManager transactionManager,
                            MattermostUtil mattermost, MattermostSentREP sent) {
        this.transactionalDataSource = transactionalDataSource;
        this.jdbc = new JdbcTemplate(transactionalDataSource);
        this.jdbc.setQueryTimeout(5);
        this.transaction = new TransactionTemplate(transactionManager);
        this.mattermost = mattermost;
        this.sent = sent;
    }

    public String enqueue(String channel, String category, String message) {
        if (!shared || HotdealDigest.matches(category)) {
            throw new IllegalStateException("General outbox disabled or invalid category");
        }
        return insert(UUID.randomUUID().toString(), channel, category, message);
    }

    public String enqueueHotdealDm(String channel, boolean fallback, String message) {
        if (HotdealDm.recipient(channel).isEmpty() || (!shared && !hotdeal.canPublish(true))) {
            throw new IllegalStateException("Invalid hotdeal DM destination or disabled outbox");
        }
        return insert(UUID.randomUUID().toString(), channel,
                fallback ? HotdealDm.FALLBACK : HotdealDm.PRIMARY, message);
    }

    public String enqueueDigest(LocalDateTime now, boolean fallback, String message) {
        return enqueueDigest(now, 0, fallback, message);
    }

    public String enqueueDigest(LocalDateTime now, int part, boolean fallback, String message) {
        return insert(HotdealDigest.id(now, part), HotdealDigest.CHANNEL,
                fallback ? HotdealDigest.FALLBACK : HotdealDigest.PRIMARY, message);
    }

    private String insert(String id, String channel, String category, String message) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(transactionalDataSource)) {
            throw new IllegalStateException("Mattermost outbox must use the batch chunk transaction");
        }
        jdbc.update("""
                INSERT INTO MATTERMOST_OUTBOX (id, channel_id, category, message, state, not_before, created_at)
                VALUES (?, ?, ?, ?, 'QUEUED', CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                """, id, channel, category, message);
        HotdealEvents.delivery(category, HotdealEvents.Delivery.QUEUED);
        return id;
    }

    @Scheduled(fixedDelayString = "#{${batch.dispatch.enabled:false} ? ${batch.dispatch.mattermost-poll-ms:2000} : 15000}")
    void sendNext() {
        // Isolated workers must never claim, expire or block other batches or disabled destinations.
        String scope = "";
        if (!shared) {
            boolean channel = hotdeal.canPublish(false);
            boolean dm = hotdeal.canPublish(true);
            if (!channel && !dm) return;
            scope = channel && dm ? " AND (" + HotdealDigest.FILTER + " OR " + HotdealDm.FILTER + ")"
                    : " AND " + (dm ? HotdealDm.FILTER : HotdealDigest.FILTER);
        }
        int expired = jdbc.update("""
                UPDATE MATTERMOST_OUTBOX SET state = 'REVIEW', lease_until = NULL
                WHERE state = 'SENDING' AND lease_until < CURRENT_TIMESTAMP(6)
                """ + scope);
        if (expired > 0) {
            log.warn("{} Mattermost deliveries need review after interruption", expired);
        }
        jdbc.query("""
                SELECT id, channel_id, category, message FROM MATTERMOST_OUTBOX
                WHERE state = 'QUEUED' AND not_before <= CURRENT_TIMESTAMP(6)
                """ + scope + " ORDER BY not_before, created_at, id LIMIT 4",
                (row, index) -> new Delivery(row.getString("id"), row.getString("channel_id"),
                        row.getString("category"), row.getString("message")))
                .stream().filter(this::claim).findFirst().ifPresent(this::send);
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
        boolean legacyHotdeal = "hotdeal".equals(delivery.category());
        if (legacyHotdeal || delivery.category().startsWith("hotdeal-")) {
            boolean dm = HotdealDm.matches(delivery.category());
            boolean validTarget = dm ? HotdealDm.recipient(delivery.channel()).isPresent()
                    : HotdealDigest.matches(delivery.category()) && HotdealDigest.CHANNEL.equals(delivery.channel());
            boolean paused = !validTarget || !hotdeal.canPublish(dm)
                    || delivery.category().startsWith("hotdeal-fallback") && !hotdeal.isPublishFallback();
            return claimHotdeal(delivery, paused);
        }
        return jdbc.update("""
                UPDATE MATTERMOST_OUTBOX SET state = 'SENDING', lease_until = TIMESTAMPADD(SECOND, 120, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND state = 'QUEUED' AND not_before <= CURRENT_TIMESTAMP(6)
                """, delivery.id()) == 1;
    }

    private boolean claimHotdeal(Delivery delivery, boolean paused) {
        // The stored message is an immutable group. Never send an outdated group,
        // even if a later collection discovered the expiry after it was enqueued.
        if (!paused) {
            var now = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
            boolean digest = HotdealDigest.matches(delivery.category());
            int claimed = jdbc.update("""
                    UPDATE MATTERMOST_OUTBOX SET state='SENDING', lease_until=TIMESTAMPADD(SECOND, 120, CURRENT_TIMESTAMP(6))
                    WHERE id=? AND state='QUEUED' AND not_before <= CURRENT_TIMESTAMP(6)
                      AND created_at > TIMESTAMPADD(MINUTE, ?, CURRENT_TIMESTAMP(6))
                      AND EXISTS (SELECT 1 FROM HOTDEAL_DELIVERY WHERE outbox_id=?)
                      AND NOT EXISTS (
                        SELECT 1 FROM HOTDEAL_DELIVERY d LEFT JOIN HOTDEAL_ITEM i ON i.id=d.item_id
                        WHERE d.outbox_id=? AND (d.channel_id<>? OR i.id IS NULL OR i.is_expired=TRUE
                          OR (i.is_fallback=TRUE AND NOT ?) OR i.posted_at > ?
                          OR (CASE WHEN ? THEN i.first_seen_at ELSE i.posted_at END) < ?))
                    """, delivery.id(), digest ? -10 : -15,
                    delivery.id(), delivery.id(), delivery.channel(),
                    delivery.category().startsWith("hotdeal-fallback"), now, digest, now.minusHours(digest ? 24 : 1));
            if (claimed == 1) return true;
        }
        if (jdbc.update("""
                UPDATE MATTERMOST_OUTBOX SET state='REVIEW' WHERE id=? AND state='QUEUED'
                    AND not_before <= CURRENT_TIMESTAMP(6)
                """, delivery.id()) == 1) {
            log.warn("Paused, invalid or expired hotdeal delivery needs review: outboxId={}", delivery.id());
            HotdealEvents.delivery(delivery.category(), HotdealEvents.Delivery.REVIEW);
        }
        return false;
    }

    private void send(Delivery delivery) {
        try {
            var response = switch (delivery.category()) {
                case HotdealDigest.PRIMARY, HotdealDigest.FALLBACK -> mattermost.sendHotdealChannel(delivery.message());
                case HotdealDm.PRIMARY, HotdealDm.FALLBACK -> mattermost.sendHotdealDirect(delivery.message(), delivery.channel());
                default -> mattermost.send(delivery.message(), delivery.channel());
            };
            String postId = confirmedPostId(response);
            transaction.executeWithoutResult(status -> {
                int updated = jdbc.update("""
                        UPDATE MATTERMOST_OUTBOX SET state = 'SENT', post_id = ?, lease_until = NULL
                        WHERE id = ? AND state IN ('SENDING', 'REVIEW')
                        """, postId, delivery.id());
                if (updated != 1) {
                    throw new IllegalStateException("Mattermost delivery state changed before it could be confirmed");
                }
                // The verified outbox ID is the only retention record. Keep legacy deletion readers out.
                String category = delivery.category();
                if (category.startsWith("hotdeal-")) {
                    HotdealEvents.delivery(category, HotdealEvents.Delivery.SENT);
                    return;
                }
                sent.save(MattermostSentEntity.builder().sentId(postId).category(category).build());
            });
            // Statistics cannot change a verified SENT delivery or trigger a retry.
            if (HotdealDigest.matches(delivery.category())) {
                try {
                    HotdealEvents.confirmedLinks(delivery.message());
                    var oldest = jdbc.queryForObject("""
                            SELECT MIN(i.first_seen_at) FROM HOTDEAL_DELIVERY d
                            JOIN HOTDEAL_ITEM i ON i.id=d.item_id WHERE d.outbox_id=?
                            """, LocalDateTime.class, delivery.id());
                    if (oldest != null) HotdealEvents.confirmedDelay(oldest);
                } catch (RuntimeException unavailable) {
                    log.warn("Hotdeal channel statistics unavailable: {}", unavailable.getClass().getSimpleName());
                }
            }
        } catch (MattermostResetBlockedException paused) {
            jdbc.update("""
                    UPDATE MATTERMOST_OUTBOX SET state = 'QUEUED', lease_until = NULL,
                        not_before = TIMESTAMPADD(SECOND, 15, CURRENT_TIMESTAMP(6))
                    WHERE id = ? AND state = 'SENDING'
                    """, delivery.id());
        } catch (RuntimeException failure) {
            if (delivery.category().startsWith("hotdeal-")) {
                log.error("Hotdeal delivery needs review: outboxId={} failure={}", delivery.id(), failure.getClass().getSimpleName());
            } else {
                log.error("Mattermost delivery needs review: outboxId={}", delivery.id(), failure);
            }
            if (jdbc.update("UPDATE MATTERMOST_OUTBOX SET state = 'REVIEW', lease_until = NULL WHERE id = ? AND state = 'SENDING'",
                    delivery.id()) == 1) {
                HotdealEvents.delivery(delivery.category(), HotdealEvents.Delivery.REVIEW);
            }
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
