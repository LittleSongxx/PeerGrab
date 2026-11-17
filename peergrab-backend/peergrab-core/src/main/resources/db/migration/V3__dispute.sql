-- 争议与仲裁证据：争议单、双方证据、裁决记录。
CREATE TABLE IF NOT EXISTS dispute_case (
  id         BIGINT      NOT NULL,
  errand_id  BIGINT      NOT NULL,
  campus_id  BIGINT      NOT NULL,
  opened_by  BIGINT      NOT NULL,
  reason     VARCHAR(255) NOT NULL,
  status     VARCHAR(16) NOT NULL DEFAULT 'OPEN',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_dispute_errand (errand_id),
  KEY idx_dispute_status (status, created_at),
  CONSTRAINT ck_dispute_status CHECK (status IN ('OPEN','ARBITRATING','RESOLVED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='争议单';

CREATE TABLE IF NOT EXISTS dispute_evidence (
  id          BIGINT      NOT NULL,
  dispute_id  BIGINT      NOT NULL,
  uploader_id BIGINT      NOT NULL,
  side        VARCHAR(16) NOT NULL,
  file_id     BIGINT      NULL,
  content     TEXT        NULL,
  created_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_evidence_dispute (dispute_id, id),
  CONSTRAINT ck_evidence_side CHECK (side IN ('PUBLISHER','RUNNER'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='争议证据（文本或文件）';

CREATE TABLE IF NOT EXISTS arbitration_record (
  id                    BIGINT      NOT NULL,
  dispute_id            BIGINT      NOT NULL,
  errand_id             BIGINT      NOT NULL,
  arbitrator_id         BIGINT      NOT NULL,
  favor                 VARCHAR(16) NOT NULL,
  runner_gross_cents    BIGINT      NOT NULL DEFAULT 0,
  runner_net_cents      BIGINT      NOT NULL DEFAULT 0,
  commission_cents      BIGINT      NOT NULL DEFAULT 0,
  publisher_refund_cents BIGINT     NOT NULL DEFAULT 0,
  reason                VARCHAR(500) NULL,
  biz_no                VARCHAR(64) NOT NULL,
  created_at            DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_arbitration_dispute (dispute_id),
  UNIQUE KEY uk_arbitration_biz (biz_no),
  KEY idx_arbitration_errand (errand_id),
  CONSTRAINT ck_arbitration_favor CHECK (favor IN ('RUNNER','PUBLISHER','SPLIT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='仲裁裁决记录';