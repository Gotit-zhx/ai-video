CREATE TABLE finance_shopee_wallet_payments (
    organization_id CHAR(36) NOT NULL,
    shop_id CHAR(36) NOT NULL,
    transaction_id VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    batch CHAR(36) NOT NULL DEFAULT '',
    occurred_at DATETIME(6) NOT NULL,
    business_date DATE NOT NULL,
    currency VARCHAR(8) NOT NULL,
    amount DECIMAL(24,6) NOT NULL,
    money_flow VARCHAR(16) NOT NULL,
    status VARCHAR(32) NOT NULL,
    transaction_type VARCHAR(96) NOT NULL,
    description VARCHAR(512) NOT NULL DEFAULT '',
    PRIMARY KEY (organization_id,shop_id,batch,transaction_id),
    KEY idx_shopee_wallet_date (organization_id,shop_id,batch,business_date,occurred_at),
    KEY idx_shopee_wallet_pending (organization_id,shop_id,batch,status,business_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE finance_shopee_wallet_coverage (
    organization_id CHAR(36) NOT NULL,
    shop_id CHAR(36) NOT NULL,
    business_date DATE NOT NULL,
    checked_at DATETIME(6) NOT NULL,
    PRIMARY KEY (organization_id,shop_id,business_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT INTO finance_api_pacing(platform,channel,interval_seconds) VALUES('SHOPEE','SHOPEE_WALLET',5);
INSERT IGNORE INTO finance_sync_states(organization_id,user_id,shop_id,channel)
SELECT organization_id,user_id,id,'SHOPEE_WALLET' FROM finance_connections
WHERE platform='SHOPEE' AND status='ACTIVE';
