-- Preserve existing business numbers and ledger references.
ALTER TABLE recharge_order
  ADD COLUMN request_id VARCHAR(48) COLLATE utf8mb4_bin NULL,
  ADD COLUMN next_attempt_at DATETIME(3) NULL,
  ADD COLUMN attempt_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  ADD UNIQUE KEY uk_recharge_user_request (user_id, request_id),
  ADD KEY idx_recharge_recovery (status, next_attempt_at, id);

UPDATE recharge_order
   SET request_id = SUBSTRING(biz_no, LENGTH('recharge-req:') + 1)
 WHERE biz_no LIKE 'recharge-req:%';

UPDATE recharge_order SET next_attempt_at = NOW(3) WHERE status = 'PENDING';

ALTER TABLE withdraw_request
  DROP CHECK ck_withdraw_status,
  ADD CONSTRAINT ck_withdraw_status CHECK (
    status IN ('PENDING','PAYING','APPROVED','REJECTED','CANCELLED','FAILED')),
  ADD COLUMN request_id VARCHAR(48) COLLATE utf8mb4_bin NULL,
  ADD COLUMN next_attempt_at DATETIME(3) NULL,
  ADD COLUMN attempt_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  ADD COLUMN channel_trade_no VARCHAR(64) NULL,
  ADD UNIQUE KEY uk_withdraw_user_request (user_id, request_id),
  ADD KEY idx_withdraw_recovery (status, next_attempt_at, id);

UPDATE withdraw_request
   SET request_id = SUBSTRING(biz_no, LENGTH('withdraw-req:') + 1)
 WHERE biz_no LIKE 'withdraw-req:%';
