CREATE TABLE IF NOT EXISTS MATTERMOST_OUTBOX (
    id CHAR(36) NOT NULL PRIMARY KEY,
    channel_id VARCHAR(64) NOT NULL,
    category VARCHAR(32) NOT NULL,
    message TEXT NOT NULL,
    state VARCHAR(16) NOT NULL,
    not_before DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    lease_until DATETIME(6),
    post_id VARCHAR(64),
    KEY idx_mattermost_outbox_pending (state, not_before, created_at),
    KEY idx_mattermost_outbox_lease (state, lease_until)
) ENGINE=InnoDB;
