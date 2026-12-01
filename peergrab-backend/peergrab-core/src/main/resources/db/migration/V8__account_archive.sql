-- 终态任务的零余额订单级账户归档，控制 wallet_account 行数；流水不归档。
CREATE TABLE IF NOT EXISTS wallet_account_archive (
  id            BIGINT      NOT NULL,
  owner_id      BIGINT      NOT NULL,
  owner_type    VARCHAR(16) NOT NULL,
  available     BIGINT      NOT NULL,
  frozen        BIGINT      NOT NULL,
  version       BIGINT      NOT NULL,
  created_at    DATETIME(3) NOT NULL,
  archived_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  archive_reason VARCHAR(64) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_archive_owner (owner_id, owner_type),
  KEY idx_archive_time (archived_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='钱包账户归档';