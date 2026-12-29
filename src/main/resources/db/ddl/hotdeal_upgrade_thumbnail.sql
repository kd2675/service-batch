-- Existing MySQL 8 HOTDEAL_ITEM only. Skip if thumbnail_url is already present.
ALTER TABLE HOTDEAL_ITEM ADD COLUMN thumbnail_url VARCHAR(1024) NULL, ALGORITHM=INSTANT;
