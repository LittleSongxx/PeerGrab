-- 双向评价：每个任务每个用户只能评一次；评价聚合写入 app_user。
CREATE TABLE IF NOT EXISTS review (
  id            BIGINT      NOT NULL,
  errand_id     BIGINT      NOT NULL,
  reviewer_id   BIGINT      NOT NULL,
  reviewee_id   BIGINT      NOT NULL,
  reviewer_role VARCHAR(16) NOT NULL,
  rating        TINYINT     NOT NULL,
  content       VARCHAR(500) NULL,
  tags          JSON        NULL,
  created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_review_errand_reviewer (errand_id, reviewer_id),
  KEY idx_review_reviewee (reviewee_id, created_at),
  KEY idx_review_reviewer (reviewer_id, created_at),
  CONSTRAINT ck_review_rating CHECK (rating BETWEEN 1 AND 5),
  CONSTRAINT ck_review_role CHECK (reviewer_role IN ('PUBLISHER','RUNNER')),
  CONSTRAINT ck_review_not_self CHECK (reviewer_id <> reviewee_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='任务双向评价';