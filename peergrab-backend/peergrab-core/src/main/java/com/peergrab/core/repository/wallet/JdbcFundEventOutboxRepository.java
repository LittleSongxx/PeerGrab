package com.peergrab.core.repository.wallet;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Worker 读取持久资金事件；发送成功后才改为 SENT，超过重试上限进入 DEAD。 */
@Repository
public class JdbcFundEventOutboxRepository {

    private static final int MAX_ERROR_CHARS = 500;

    private final JdbcTemplate jdbc;

    public JdbcFundEventOutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record PendingEvent(String bizNo, String type, long errandId, long publisherId,
                               long runnerId, long amountCents, long commissionCents, int retryCount) {}
    public record ClaimedEvent(PendingEvent event, String claimToken) {}
    public record DeadEvent(PendingEvent event, String lastError, Timestamp deadAt) {}

    public List<PendingEvent> findPending(int limit) {
        return jdbc.query("""
                SELECT biz_no, event_type, errand_id, publisher_id, runner_id,
                       amount_cents, commission_cents, retry_count
                  FROM fund_event_outbox
                 WHERE status = 'PENDING' AND next_retry_at <= NOW(3)
                 ORDER BY next_retry_at, biz_no
                 LIMIT ?
                """, (rs, row) -> new PendingEvent(
                rs.getString("biz_no"), rs.getString("event_type"), rs.getLong("errand_id"),
                rs.getLong("publisher_id"), rs.getLong("runner_id"), rs.getLong("amount_cents"),
                rs.getLong("commission_cents"), rs.getInt("retry_count")), limit);
    }

    public List<ClaimedEvent> claimPending(int limit) {
        List<PendingEvent> candidates = jdbc.query("""
                SELECT biz_no, event_type, errand_id, publisher_id, runner_id,
                       amount_cents, commission_cents, retry_count
                  FROM fund_event_outbox
                 WHERE status = 'PENDING' AND next_retry_at <= NOW(3)
                   AND (claim_until IS NULL OR claim_until < NOW(3))
                 ORDER BY next_retry_at, biz_no LIMIT ?
                """, (rs, row) -> new PendingEvent(
                rs.getString("biz_no"), rs.getString("event_type"), rs.getLong("errand_id"),
                rs.getLong("publisher_id"), rs.getLong("runner_id"), rs.getLong("amount_cents"),
                rs.getLong("commission_cents"), rs.getInt("retry_count")), limit);
        List<ClaimedEvent> claimed = new ArrayList<>(candidates.size());
        for (PendingEvent event : candidates) {
            String token = UUID.randomUUID().toString();
            int rows = jdbc.update("""
                    UPDATE fund_event_outbox
                       SET claim_token = ?, claim_until = TIMESTAMPADD(SECOND, 120, NOW(3))
                     WHERE biz_no = ? AND status = 'PENDING' AND next_retry_at <= NOW(3)
                       AND (claim_until IS NULL OR claim_until < NOW(3))
                    """, token, event.bizNo());
            if (rows == 1) claimed.add(new ClaimedEvent(event, token));
        }
        return claimed;
    }

    public boolean markClaimedSent(String bizNo, String claimToken) {
        return jdbc.update("""
                UPDATE fund_event_outbox SET status = 'SENT', claim_token = NULL, claim_until = NULL
                 WHERE biz_no = ? AND status = 'PENDING' AND claim_token = ?
                """, bizNo, claimToken) == 1;
    }

    /** 预算耗尽时释放未处理事件的领取租约，避免空占 120 秒。 */
    public void releaseClaim(String bizNo, String claimToken) {
        jdbc.update("""
                UPDATE fund_event_outbox
                   SET claim_token = NULL, claim_until = NULL
                 WHERE biz_no = ? AND status = 'PENDING' AND claim_token = ?
                """, bizNo, claimToken);
    }

    /**
     * 失败重试：超过 maxRetry 转 DEAD，保留最后错误和死亡时间，等待人工重放。
     * 资金事件不能静默丢弃；DEAD 表示“停止自动重试，需要人处理”，不是删除。
     */
    public boolean markClaimedRetry(String bizNo, String claimToken, int maxRetry, String lastError) {
        // MySQL evaluates single-row UPDATE assignments left to right.
        // Keep retry_count last so all decisions use the same increment.
        String error = truncate(lastError);
        int limit = Math.max(1, maxRetry);
        return jdbc.update("""
                UPDATE fund_event_outbox
                   SET status = CASE WHEN retry_count + 1 >= ? THEN 'DEAD' ELSE 'PENDING' END,
                       last_error = ?,
                       dead_at = CASE WHEN retry_count + 1 >= ? THEN NOW(3) ELSE dead_at END,
                       next_retry_at = CASE WHEN retry_count + 1 >= ?
                                             THEN NOW(3)
                                             ELSE TIMESTAMPADD(SECOND,
                                                  LEAST(POWER(2, LEAST(retry_count + 1, 9)), 300), NOW(3))
                                        END,
                       claim_token = NULL, claim_until = NULL, retry_count = retry_count + 1
                 WHERE biz_no = ? AND status = 'PENDING' AND claim_token = ?
                """, limit, error, limit, limit, bizNo, claimToken) == 1;
    }

    public void markSent(String bizNo) {
        jdbc.update("UPDATE fund_event_outbox SET status = 'SENT' WHERE biz_no = ? AND status = 'PENDING'", bizNo);
    }

    /** 无 claim 的兼容重试入口（scan-only/fallback 老路径使用）。 */
    public void markRetry(String bizNo, int maxRetry, String lastError) {
        // MySQL evaluates single-row UPDATE assignments left to right.
        // Keep retry_count last so all decisions use the same increment.
        String error = truncate(lastError);
        int limit = Math.max(1, maxRetry);
        jdbc.update("""
                UPDATE fund_event_outbox
                   SET status = CASE WHEN retry_count + 1 >= ? THEN 'DEAD' ELSE 'PENDING' END,
                       last_error = ?,
                       dead_at = CASE WHEN retry_count + 1 >= ? THEN NOW(3) ELSE dead_at END,
                       next_retry_at = CASE WHEN retry_count + 1 >= ?
                                             THEN NOW(3)
                                             ELSE TIMESTAMPADD(SECOND,
                                                  LEAST(POWER(2, LEAST(retry_count + 1, 9)), 300), NOW(3))
                                        END,
                       retry_count = retry_count + 1
                 WHERE biz_no = ? AND status = 'PENDING' AND claim_token IS NULL
                """, limit, error, limit, limit, bizNo);
    }

    public List<DeadEvent> findDead(int limit) {
        return jdbc.query("""
                SELECT biz_no, event_type, errand_id, publisher_id, runner_id,
                       amount_cents, commission_cents, retry_count, last_error, dead_at
                  FROM fund_event_outbox
                 WHERE status = 'DEAD'
                 ORDER BY dead_at, biz_no
                 LIMIT ?
                """, (rs, row) -> new DeadEvent(
                new PendingEvent(
                        rs.getString("biz_no"), rs.getString("event_type"), rs.getLong("errand_id"),
                        rs.getLong("publisher_id"), rs.getLong("runner_id"), rs.getLong("amount_cents"),
                        rs.getLong("commission_cents"), rs.getInt("retry_count")),
                rs.getString("last_error"), rs.getTimestamp("dead_at")), limit);
    }

    /** 人工重放：只允许 DEAD 回到 PENDING；重复调用对已 PENDING 记录无副作用。 */
    public boolean replayDead(String bizNo) {
        return jdbc.update("""
                UPDATE fund_event_outbox
                   SET status = 'PENDING', retry_count = 0, next_retry_at = NOW(3),
                       dead_at = NULL, last_error = NULL,
                       claim_token = NULL, claim_until = NULL
                 WHERE biz_no = ? AND status = 'DEAD'
                """, bizNo) == 1;
    }

    public long countDead() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM fund_event_outbox WHERE status = 'DEAD'", Long.class);
        return count == null ? 0L : count;
    }

    private static String truncate(String error) {
        if (error == null) return null;
        return error.length() <= MAX_ERROR_CHARS ? error : error.substring(0, MAX_ERROR_CHARS);
    }
}
