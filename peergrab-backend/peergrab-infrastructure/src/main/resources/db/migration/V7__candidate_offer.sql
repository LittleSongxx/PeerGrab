-- 候选队列持久化：Redis 只做可选加速，DB 是权威事实源（租约 + SKIP LOCKED）。
CREATE TABLE IF NOT EXISTS candidate_offer (
  id          BIGINT      NOT NULL,
  campus_id   BIGINT      NOT NULL,
  errand_id   BIGINT      NOT NULL,
  runner_id   BIGINT      NOT NULL,
  round       INT         NOT NULL,
  priority    BIGINT      NOT NULL COMMENT '越小越优先：抢单时间毫秒 - 信用分*10',
  status      VARCHAR(16) NOT NULL DEFAULT 'OFFERED',
  claim_id    CHAR(36)    CHARACTER SET ascii COLLATE ascii_bin NULL,
  lease_until DATETIME(3) NULL,
  created_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_candidate_round_runner (errand_id, round, runner_id),
  KEY idx_candidate_poll (errand_id, status, priority, id),
  KEY idx_candidate_lease (status, lease_until),
  CONSTRAINT ck_candidate_status CHECK (status IN ('OFFERED','CLAIMED','ACKED','EXPIRED','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='候选队列（DB 权威，可审计）';