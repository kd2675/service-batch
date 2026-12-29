-- MySQL 8, apply once to an existing installation before deploying new workers.
-- Existing deliveries retain their original primary key and NULL snapshots.
ALTER TABLE HOTDEAL_ITEM ADD COLUMN product_key VARCHAR(40) NULL,
    ADD COLUMN post_key VARCHAR(56) NULL, ALGORITHM=INSTANT;

ALTER TABLE HOTDEAL_DELIVERY
    ADD COLUMN sent_title VARCHAR(512) NULL,
    ADD COLUMN sent_currency CHAR(3) NULL,
    ADD COLUMN sent_price DECIMAL(19,4) NULL,
    ADD COLUMN sent_shipping DECIMAL(19,4) NULL,
    ADD COLUMN sent_merchant VARCHAR(128) NULL,
    ALGORITHM=INSTANT;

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
