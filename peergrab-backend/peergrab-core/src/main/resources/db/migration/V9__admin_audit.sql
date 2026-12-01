CREATE TABLE IF NOT EXISTS admin_audit_log (
  id          BIGINT      NOT NULL,
  admin_id    BIGINT      NOT NULL,
  action      VARCHAR(32) NOT NULL,
  target_type VARCHAR(32) NOT NULL,
  target_id   BIGINT      NOT NULL,
  detail      JSON        NULL,
  created_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_admin_audit_admin (admin_id, created_at),
  KEY idx_admin_audit_target (target_type, target_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='后台操作审计';