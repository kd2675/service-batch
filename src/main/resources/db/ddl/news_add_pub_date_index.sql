-- Supports ordered archival by publication date and ID.
ALTER TABLE CRAWLING.NEWS
    ADD INDEX idx_news_pub_date_id (pubDate, id),
    ALGORITHM=INPLACE,
    LOCK=NONE;
