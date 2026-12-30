-- Crawling DB. All times in the hotdeal tables use Asia/Seoul.
-- The legacy HOT_DEAL rows and their numeric IDs are intentionally separate.
CREATE TABLE IF NOT EXISTS HOTDEAL_SOURCE_STATE (
    feed VARCHAR(32) NOT NULL PRIMARY KEY,
    result VARCHAR(32) NOT NULL,
    failure_count INT NOT NULL,
    last_attempt_at DATETIME(6) NOT NULL,
    last_success_at DATETIME(6),
    next_attempt_at DATETIME(6),
    etag VARCHAR(512),
    stale_sources VARCHAR(255) NOT NULL
) ENGINE=InnoDB;

-- Pending JSON cursors are replaced atomically with the accepted pages of one cycle.
CREATE TABLE IF NOT EXISTS HOTDEAL_SHEET_GAP (
    queue_position INT NOT NULL PRIMARY KEY,
    next_cursor VARCHAR(2048) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS HOTDEAL_ITEM (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    provider VARCHAR(32) NOT NULL,
    external_key VARCHAR(512) NOT NULL,
    source_site VARCHAR(32) NOT NULL,
    title VARCHAR(512) NOT NULL,
    link VARCHAR(2048) NOT NULL,
    currency CHAR(3) NOT NULL,
    price_amount DECIMAL(19,4),
    shipping_amount DECIMAL(19,4),
    merchant VARCHAR(128) NOT NULL,
    category VARCHAR(128) NOT NULL,
    posted_at DATETIME(6) NOT NULL,
    first_seen_at DATETIME(6) NOT NULL,
    last_seen_at DATETIME(6) NOT NULL,
    is_fallback BOOLEAN NOT NULL,
    is_expired BOOLEAN NOT NULL,
    channel_pending BOOLEAN NOT NULL,
    dm_pending BOOLEAN NOT NULL,
    channel_on_confirmation BOOLEAN NOT NULL DEFAULT FALSE,
    dm_on_confirmation BOOLEAN NOT NULL DEFAULT FALSE,
    thumbnail_url VARCHAR(1024) NULL,
    origin_url VARCHAR(512) NULL,
    product_key VARCHAR(40) NULL,
    post_key VARCHAR(56) NULL,
    purchase_url VARCHAR(512) NULL,
    UNIQUE KEY uq_hotdeal_post (provider, external_key),
    KEY idx_hotdeal_channel (channel_pending, posted_at),
    KEY idx_hotdeal_dm (dm_pending, posted_at),
    KEY idx_hotdeal_retention (last_seen_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS HOTDEAL_DELIVERY (
    item_id BIGINT NOT NULL,
    channel_id VARCHAR(64) NOT NULL,
    outbox_id CHAR(36) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    sent_title VARCHAR(512) NULL,
    sent_currency CHAR(3) NULL,
    sent_price DECIMAL(19,4) NULL,
    sent_shipping DECIMAL(19,4) NULL,
    sent_merchant VARCHAR(128) NULL,
    PRIMARY KEY (item_id, channel_id),
    KEY idx_hotdeal_delivery_time (created_at),
    KEY idx_hotdeal_delivery_outbox (outbox_id)
) ENGINE=InnoDB;

-- No DM addresses, keywords, message bodies or affiliate links in decision history.
CREATE TABLE IF NOT EXISTS HOTDEAL_DUPLICATE (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    item_id BIGINT NOT NULL,
    matched_item_id BIGINT NOT NULL,
    target VARCHAR(8) NOT NULL,
    reason VARCHAR(16) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    KEY idx_duplicate_time (created_at),
    KEY idx_duplicate_item (item_id)
) ENGINE=InnoDB;
