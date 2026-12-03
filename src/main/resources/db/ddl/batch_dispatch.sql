CREATE TABLE IF NOT EXISTS BATCH_DISPATCH (
    run_id CHAR(36) NOT NULL,
    kind VARCHAR(12) NOT NULL,
    job_type VARCHAR(96) NOT NULL,
    run_key VARCHAR(128) NOT NULL,
    payload TEXT NOT NULL,
    state VARCHAR(16) NOT NULL,
    available_at DATETIME(6) NOT NULL,
    accepted_at DATETIME(6) NOT NULL,
    started_at DATETIME(6),
    finished_at DATETIME(6),
    lease_until DATETIME(6),
    claim_token CHAR(36),
    PRIMARY KEY (run_id),
    UNIQUE (kind, job_type, run_key),
    KEY idx_batch_dispatch_queue (state, kind, available_at, accepted_at),
    KEY idx_batch_dispatch_lease (state, lease_until)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS BATCH_NEWS_CHECKPOINT (
    source VARCHAR(32) NOT NULL PRIMARY KEY,
    collected_until DATETIME(6) NOT NULL
) ENGINE=InnoDB;
