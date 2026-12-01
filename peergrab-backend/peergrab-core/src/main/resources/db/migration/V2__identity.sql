-- 身份/RBAC/学生认证/文件元数据。保留固定演示 ID，但身份真值进入数据库。
CREATE TABLE IF NOT EXISTS app_user (
  id           BIGINT      NOT NULL,
  username     VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  nickname     VARCHAR(32) NOT NULL,
  campus_id    BIGINT      NOT NULL DEFAULT 1,
  status       VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  rating_avg   DECIMAL(3,2) NOT NULL DEFAULT 0.00,
  rating_count INT         NOT NULL DEFAULT 0,
  created_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_user_username (username),
  KEY idx_user_campus (campus_id, status),
  CONSTRAINT ck_user_status CHECK (status IN ('ACTIVE','DISABLED')),
  CONSTRAINT ck_user_rating CHECK (rating_avg >= 0 AND rating_avg <= 5 AND rating_count >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='平台用户';

CREATE TABLE IF NOT EXISTS user_credential (
  user_id       BIGINT       NOT NULL,
  password_hash VARCHAR(100) NOT NULL COMMENT 'BCrypt',
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='登录凭证';

CREATE TABLE IF NOT EXISTS user_role (
  user_id BIGINT      NOT NULL,
  role    VARCHAR(16) NOT NULL,
  PRIMARY KEY (user_id, role),
  KEY idx_role_user (role, user_id),
  CONSTRAINT ck_user_role CHECK (role IN ('USER','ARBITRATOR','ADMIN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='RBAC 角色';

CREATE TABLE IF NOT EXISTS stored_file (
  id            BIGINT       NOT NULL,
  owner_id      BIGINT       NOT NULL,
  purpose       VARCHAR(32)  NOT NULL,
  storage_key   VARCHAR(255) NOT NULL,
  original_name VARCHAR(128) NULL,
  content_type  VARCHAR(64)  NOT NULL,
  size_bytes    BIGINT       NOT NULL,
  sha256        CHAR(64)     NOT NULL,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_file_owner (owner_id, purpose, id),
  CONSTRAINT ck_file_purpose CHECK (purpose IN ('STUDENT_CARD','DISPUTE_EVIDENCE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='上传文件元数据（本地存储适配器）';

CREATE TABLE IF NOT EXISTS student_verification (
  id               BIGINT      NOT NULL,
  user_id          BIGINT      NOT NULL,
  campus_id        BIGINT      NOT NULL,
  real_name        VARCHAR(32) NOT NULL,
  student_no       VARCHAR(32) NOT NULL,
  school           VARCHAR(64) NOT NULL,
  evidence_file_id BIGINT      NULL,
  gps_lat          DECIMAL(10,7) NULL,
  gps_lng          DECIMAL(10,7) NULL,
  gps_distance_m   INT         NULL,
  status           VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  reviewer_id      BIGINT      NULL,
  review_comment   VARCHAR(255) NULL,
  reviewed_at      DATETIME(3) NULL,
  created_at       DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at       DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_verification_user (user_id),
  KEY idx_verification_status (status, created_at),
  CONSTRAINT ck_verification_status CHECK (status IN ('PENDING','APPROVED','REJECTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='学生认证（一用户一活跃档案，重新提交覆盖为 PENDING）';

INSERT IGNORE INTO app_user (id, username, nickname, campus_id, status) VALUES
  (1001, 'publisher1001', '发单同学 1001', 1, 'ACTIVE'),
  (2001, 'runner2001',   '跑腿同学 2001', 1, 'ACTIVE'),
  (2002, 'runner2002',   '跑腿同学 2002', 1, 'ACTIVE'),
  (9001, 'arbitrator9001','平台仲裁员 9001', 1, 'ACTIVE'),
  (9002, 'admin9002',     '平台管理员 9002', 1, 'ACTIVE');

INSERT IGNORE INTO user_role (user_id, role) VALUES
  (1001, 'USER'), (2001, 'USER'), (2002, 'USER'),
  (9001, 'ARBITRATOR'), (9002, 'ADMIN');

INSERT IGNORE INTO student_verification
  (id, user_id, campus_id, real_name, student_no, school, status, reviewer_id, review_comment, reviewed_at)
VALUES
  (6101, 2001, 1, '演示跑腿 2001', 'S2001001', '演示大学', 'APPROVED', 9002, 'seed', NOW(3)),
  (6102, 2002, 1, '演示跑腿 2002', 'S2002001', '演示大学', 'APPROVED', 9002, 'seed', NOW(3));