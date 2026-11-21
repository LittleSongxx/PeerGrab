-- V11：审计幂等 + 资金 Outbox 死信字段
--
-- 1) 审计日志改为与资金动作同事务写入后，同一 (biz_no, action) 只应存在一条；
--    先清理可能的历史重复，再补唯一键。
-- 2) 资金事件 Outbox 增加 DEAD 终态所需字段；失败重试超过上限后由 Worker
--    置为 DEAD，等待人工查询/重放，而不是无限 PENDING。

DELETE a FROM fund_audit_log a
  JOIN fund_audit_log b
    ON a.biz_no = b.biz_no
   AND a.action = b.action
   AND a.id < b.id;

ALTER TABLE fund_audit_log
  ADD UNIQUE KEY uk_fund_audit_biz_action (biz_no, action);

ALTER TABLE fund_event_outbox
  ADD COLUMN last_error VARCHAR(512) NULL AFTER retry_count,
  ADD COLUMN dead_at DATETIME(3) NULL AFTER last_error,
  ADD KEY idx_fund_outbox_dead (status, dead_at);
