ALTER TABLE notices
    ADD COLUMN claim_token VARCHAR(36) NULL,
    ADD COLUMN delivery_due DATETIME(3) NULL,
    ADD INDEX notices_delivery (state,delivery_due,created);
