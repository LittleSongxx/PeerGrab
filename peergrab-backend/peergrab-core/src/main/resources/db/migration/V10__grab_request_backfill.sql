-- V10：旧卷 baseline 到 V1 时的 grab_request 补建
--
-- 背景：历史生产库以 Flyway baselineVersion=1 接入，V1 不会在旧卷上执行；
-- 而 P13 的 grab_request 被加在 V1 基线里。结果：
--   - 全新库执行 V1：有表；
--   - 旧卷 baseline 到 V1：跳过了 V1 的建表，随后只跑 V2–V9，缺 grab_request。
--
-- 症状：/grab-v2 报 "Table 'peer_grab.grab_request' doesn't exist"，
--       Worker 的 GrabRequestRecoveryJob 每轮扫描都失败。
--
-- 本迁移只补建这一张 V1 表，使用 IF NOT EXISTS 兼容全新库；
-- 不改 V1（V1 是已发布的不可变基线，修改会破坏 Flyway checksum）。

CREATE TABLE IF NOT EXISTS grab_request (
  id                   BIGINT       NOT NULL PRIMARY KEY,
  campus_id            BIGINT       NOT NULL COMMENT '校区 ID，P6 分片键',
  errand_id            BIGINT       NOT NULL,
  runner_id            BIGINT       NOT NULL,
  operation            VARCHAR(24)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  request_id           VARCHAR(64)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  payload_hash         CHAR(64)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  request_round        INT          NOT NULL,
  base_errand_version  BIGINT       NOT NULL,
  status               VARCHAR(16)  NOT NULL,
  reservation_token    CHAR(36)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  lease_until          DATETIME(3)  NOT NULL,
  result_code          VARCHAR(64)  NULL,
  http_status          SMALLINT     NULL,
  result_json          JSON         NULL,
  created_at           DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  completed_at         DATETIME(3)  NULL,
  UNIQUE KEY uk_grab_request_scope (campus_id, runner_id, operation, request_id),
  KEY idx_grab_request_expiry (status, lease_until, id),
  KEY idx_grab_request_errand (campus_id, errand_id, status),
  CONSTRAINT ck_grab_request_status CHECK (status IN ('PROCESSING','SUCCEEDED','REJECTED','EXPIRED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='抢单请求及永久幂等守卫';
