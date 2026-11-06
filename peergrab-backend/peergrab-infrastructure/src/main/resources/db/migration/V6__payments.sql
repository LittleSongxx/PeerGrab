-- 模拟支付：充值单、提现申请、冻结记录；平台运营户（owner_id=0, PLATFORM）。
CREATE TABLE IF NOT EXISTS recharge_order (
  id               BIGINT      NOT NULL,
  biz_no           VARCHAR(64) NOT NULL,
  user_id          BIGINT      NOT NULL,
  amount_cents     BIGINT      NOT NULL,
  status           VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  channel          VARCHAR(16) NOT NULL DEFAULT 'MOCK',
  channel_trade_no VARCHAR(64) NULL,
  created_at       DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  paid_at          DATETIME(3) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_recharge_biz (biz_no),
  KEY idx_recharge_user (user_id, created_at),
  KEY idx_recharge_status (status, created_at),
  CONSTRAINT ck_recharge_amount CHECK (amount_cents > 0),
  CONSTRAINT ck_recharge_status CHECK (status IN ('PENDING','SUCCEEDED','FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='充值单（Mock 渠道）';

CREATE TABLE IF NOT EXISTS withdraw_request (
  id             BIGINT      NOT NULL,
  biz_no         VARCHAR(64) NOT NULL,
  user_id        BIGINT      NOT NULL,
  amount_cents   BIGINT      NOT NULL,
  status         VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  reviewer_id    BIGINT      NULL,
  review_comment VARCHAR(255) NULL,
  created_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  reviewed_at    DATETIME(3) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_withdraw_biz (biz_no),
  KEY idx_withdraw_user (user_id, created_at),
  KEY idx_withdraw_status (status, created_at),
  CONSTRAINT ck_withdraw_amount CHECK (amount_cents > 0),
  CONSTRAINT ck_withdraw_status CHECK (status IN ('PENDING','APPROVED','REJECTED','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='提现申请（管理员审核）';

CREATE TABLE IF NOT EXISTS wallet_hold (
  id           BIGINT      NOT NULL,
  biz_no       VARCHAR(64) NOT NULL,
  user_id      BIGINT      NOT NULL,
  amount_cents BIGINT      NOT NULL,
  status       VARCHAR(16) NOT NULL DEFAULT 'HELD',
  ref_type     VARCHAR(24) NOT NULL,
  ref_id       BIGINT      NOT NULL,
  created_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  released_at  DATETIME(3) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_hold_biz (biz_no),
  KEY idx_hold_user (user_id, created_at),
  KEY idx_hold_status (status, created_at),
  CONSTRAINT ck_hold_amount CHECK (amount_cents > 0),
  CONSTRAINT ck_hold_status CHECK (status IN ('HELD','RELEASED','REFUNDED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='钱包冻结记录';

-- 虚拟平台运营户：充值来源 / 提现去向。真实部署应替换为持牌支付/银行存管账户。
INSERT IGNORE INTO wallet_account (id, owner_id, owner_type, available, frozen, version)
VALUES (1000, 0, 'PLATFORM', 100000000, 0, 0);