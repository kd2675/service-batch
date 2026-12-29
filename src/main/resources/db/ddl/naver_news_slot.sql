-- Apply to BATCH before deploying any service-batch worker, also when durable dispatch is off.
CREATE TABLE IF NOT EXISTS BATCH_NAVER_NEWS_SLOT (
    slot_kst DATETIME NOT NULL PRIMARY KEY,
    sort_mode VARCHAR(4) NOT NULL,
    base_calls SMALLINT NOT NULL DEFAULT 0,
    extra_calls SMALLINT NOT NULL DEFAULT 0
) ENGINE=InnoDB;
