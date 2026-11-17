-- 校区楼栋与计价规则；errand 增加取送位置/距离/报价快照（旧数据为 NULL，走 legacy 金额路径）。
CREATE TABLE IF NOT EXISTS campus_building (
  id         BIGINT        NOT NULL,
  campus_id  BIGINT        NOT NULL,
  name       VARCHAR(64)   NOT NULL,
  lat        DECIMAL(10,7) NOT NULL,
  lng        DECIMAL(10,7) NOT NULL,
  floors     INT           NOT NULL DEFAULT 1,
  active     TINYINT       NOT NULL DEFAULT 1,
  created_at DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_building_campus_name (campus_id, name),
  KEY idx_building_campus_active (campus_id, active),
  CONSTRAINT ck_building_floors CHECK (floors >= 1 AND floors <= 100)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='校区楼栋（含经纬度与楼层）';

CREATE TABLE IF NOT EXISTS pricing_rule (
  id             BIGINT      NOT NULL,
  campus_id      BIGINT      NOT NULL,
  errand_type    VARCHAR(16) NOT NULL,
  base_fee_cents BIGINT      NOT NULL,
  per_km_cents   BIGINT      NOT NULL,
  per_floor_cents BIGINT     NOT NULL,
  min_fee_cents  BIGINT      NOT NULL,
  max_fee_cents  BIGINT      NOT NULL,
  active         TINYINT     NOT NULL DEFAULT 1,
  created_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_pricing_campus_type (campus_id, errand_type),
  CONSTRAINT ck_pricing_amount CHECK (base_fee_cents >= 0 AND per_km_cents >= 0 AND per_floor_cents >= 0
      AND min_fee_cents >= 0 AND max_fee_cents >= min_fee_cents)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='校区任务计价规则';

ALTER TABLE errand
  ADD COLUMN pickup_building_id   BIGINT NULL COMMENT '取件楼栋' AFTER title,
  ADD COLUMN delivery_building_id BIGINT NULL COMMENT '送达楼栋' AFTER pickup_building_id,
  ADD COLUMN pickup_floor         INT    NULL COMMENT '取件楼层' AFTER delivery_building_id,
  ADD COLUMN delivery_floor       INT    NULL COMMENT '送达楼层' AFTER pickup_floor,
  ADD COLUMN distance_meters      INT    NULL COMMENT '取送距离（米），Haversine' AFTER delivery_floor,
  ADD COLUMN pricing_rule_id      BIGINT NULL COMMENT '计价规则快照' AFTER distance_meters,
  ADD COLUMN quoted_fee_cents     BIGINT NULL COMMENT '发布时服务端报价（分）' AFTER pricing_rule_id;

INSERT IGNORE INTO campus_building (id, campus_id, name, lat, lng, floors) VALUES
  (5101, 1, '图书馆',     45.7500000, 126.6800000, 6),
  (5102, 1, '1号教学楼',  45.7512000, 126.6815000, 5),
  (5103, 1, '3号宿舍楼',  45.7488000, 126.6782000, 7),
  (5104, 1, '菜鸟驿站',   45.7525000, 126.6790000, 1),
  (5105, 1, '体育馆',     45.7465000, 126.6835000, 3),
  (5106, 1, '第一食堂',   45.7495000, 126.6760000, 2);

INSERT IGNORE INTO pricing_rule
  (id, campus_id, errand_type, base_fee_cents, per_km_cents, per_floor_cents, min_fee_cents, max_fee_cents)
VALUES
  (5201, 1, 'DELIVERY', 200, 100, 50, 200, 2000),
  (5202, 1, 'BUY',      300, 100, 50, 300, 3000),
  (5203, 1, 'QUEUE',    500,  50,  0, 500, 5000),
  (5204, 1, 'OTHER',    200,  50, 30, 200, 2000);