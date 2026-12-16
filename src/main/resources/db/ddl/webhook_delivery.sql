CREATE TABLE IF NOT EXISTS WEBHOOK_DELIVERY (
    request_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    owner_id CHAR(36) NOT NULL,
    state VARCHAR(16) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    KEY idx_webhook_delivery_expiry (expires_at)
) ENGINE=InnoDB;
