-- CRAWLING master. One row per finalized KRX KOSPI session and one per eligible stock.
CREATE TABLE IF NOT EXISTS STOCK_FLOW_DAY (
    session_no INT PRIMARY KEY,
    trade_day DATE NOT NULL UNIQUE,
    previous_day DATE NOT NULL UNIQUE,
    index_close DECIMAL(15,6) NOT NULL,
    source_id VARCHAR(48) NOT NULL,
    revision INT NOT NULL,
    digest CHAR(64) NOT NULL,
    stock_count INT NOT NULL,
    imported_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS STOCK_FLOW_DAILY (
    session_no INT NOT NULL,
    code VARCHAR(6) NOT NULL,
    stock_name VARCHAR(100) NOT NULL,
    price_ratio DECIMAL(20,12),
    turnover BIGINT NOT NULL,
    retail BIGINT NOT NULL,
    foreign_net BIGINT NOT NULL,
    institution BIGINT NOT NULL,
    pension BIGINT NOT NULL,
    private_fund BIGINT NOT NULL,
    amount_rank INT,
    strength_rank INT,
    PRIMARY KEY (session_no, code),
    CONSTRAINT fk_stock_flow_session FOREIGN KEY (session_no) REFERENCES STOCK_FLOW_DAY(session_no),
    INDEX flow_history (code, session_no),
    INDEX flow_amount (amount_rank, session_no),
    INDEX flow_strength (strength_rank, session_no)
);

-- Never read these work tables from the webhook. Bound to a dated universe before collection.
CREATE TABLE IF NOT EXISTS STOCK_FLOW_PLAN (
    trade_day DATE PRIMARY KEY,
    revision INT NOT NULL,
    stock_count INT NOT NULL,
    previous_day DATE,
    index_close DECIMAL(15,6),
    universe_hash CHAR(64)
);

CREATE TABLE IF NOT EXISTS STOCK_FLOW_STAGE (
    trade_day DATE NOT NULL,
    code VARCHAR(6) NOT NULL,
    stock_name VARCHAR(100) NOT NULL,
    price_ratio DECIMAL(20,12),
    turnover BIGINT,
    retail BIGINT,
    foreign_net BIGINT,
    institution BIGINT,
    pension BIGINT,
    private_fund BIGINT,
    PRIMARY KEY (trade_day, code),
    CONSTRAINT fk_stock_flow_plan FOREIGN KEY (trade_day) REFERENCES STOCK_FLOW_PLAN(trade_day) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS STOCK_FLOW_QUOTA (
    kst_day DATE PRIMARY KEY,
    used_calls INT NOT NULL
);
