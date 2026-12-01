-- Full original quote for durable publish retries. Existing requests retain their
-- task amount and current status; NULL means no historical fee breakdown is available.
ALTER TABLE publish_request
  ADD COLUMN quote_snapshot JSON NULL COMMENT '发布时完整服务端报价，不随规则或楼栋变化';
