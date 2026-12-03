-- Supports ordered archival when the current-news retention window grows to seven days.
ALTER TABLE CRAWLING.NEWS
    ADD INDEX idx_news_pub_date_id (pubDate, id),
    ALGORITHM=INPLACE,
    LOCK=NONE;
