-- Only for installations of the previous three-table hotdeal_collection.sql.
-- Run once and reapply hotdeal_collection.sql to create HOTDEAL_SHEET_GAP.
-- Existing observations must stay silent.
ALTER TABLE HOTDEAL_ITEM ADD (
    channel_on_confirmation BOOLEAN NOT NULL DEFAULT FALSE,
    dm_on_confirmation BOOLEAN NOT NULL DEFAULT FALSE
);
