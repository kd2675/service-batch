package com.service.batch.service.webhook.api.act;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.UUID;
import java.util.function.Supplier;

/** One autocommitted claim across instances. Never hold a DB lock during an external call. */
@Component
@ConditionalOnProperty(name = "webhook.shared-delivery.enabled", havingValue = "true")
class SharedWebhookDelivery {
    private final JdbcTemplate jdbc;

    SharedWebhookDelivery(@Qualifier("crawlingMasterDatasource") DataSource dataSource) {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(3);
        jdbc.queryForList("SELECT request_key, owner_id, state, expires_at FROM WEBHOOK_DELIVERY WHERE 1=0");
    }

    boolean dispatch(String key, Supplier<Boolean> send) {
        String owner = UUID.randomUUID().toString();
        jdbc.update("DELETE FROM WEBHOOK_DELIVERY WHERE request_key=? AND expires_at <= CURRENT_TIMESTAMP", key);
        try {
            jdbc.update("""
                    INSERT INTO WEBHOOK_DELIVERY (request_key, owner_id, state, expires_at)
                    VALUES (?, ?, 'SENDING', TIMESTAMPADD(MINUTE, 10, CURRENT_TIMESTAMP))
                    """, key, owner);
        } catch (DuplicateKeyException duplicate) {
            // Do not declare an in-progress or interrupted delivery successful.
            return jdbc.queryForList("SELECT state FROM WEBHOOK_DELIVERY WHERE request_key=?", String.class, key)
                    .contains("CONFIRMED");
        }
        boolean confirmed;
        try {
            confirmed = send.get();
        } catch (RuntimeException rejected) {
            jdbc.update("DELETE FROM WEBHOOK_DELIVERY WHERE request_key=? AND owner_id=?", key, owner);
            throw rejected;
        }
        int changed = jdbc.update("""
                UPDATE WEBHOOK_DELIVERY SET state=?, expires_at=TIMESTAMPADD(MINUTE, 10, CURRENT_TIMESTAMP)
                WHERE request_key=? AND owner_id=?
                """, confirmed ? "CONFIRMED" : "UNCONFIRMED", key, owner);
        return changed == 1 && confirmed;
    }

    @Scheduled(fixedDelay = 300000)
    void expire() {
        jdbc.update("DELETE FROM WEBHOOK_DELIVERY WHERE expires_at <= CURRENT_TIMESTAMP");
    }
}
