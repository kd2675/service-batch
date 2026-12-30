-- MySQL 8. Apply once to an existing HOTDEAL_ITEM before updating the workers.
-- Old workers ignore this nullable field. Do not infer store options from product_key.
ALTER TABLE HOTDEAL_ITEM ADD COLUMN purchase_url VARCHAR(512) NULL, ALGORITHM=INSTANT;
