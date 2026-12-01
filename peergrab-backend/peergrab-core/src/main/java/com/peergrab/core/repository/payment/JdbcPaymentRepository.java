package com.peergrab.core.repository.payment;

import com.peergrab.core.model.payment.RechargeOrder;
import com.peergrab.core.model.payment.WalletHold;
import com.peergrab.core.model.payment.WithdrawRequest;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.shared.Money;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 充值单 / 提现申请 / 冻结记录的 JDBC 实现。事务边界由应用层持有。 */
@Repository
public class JdbcPaymentRepository implements PaymentRepository {

    private final JdbcTemplate jdbc;

    public JdbcPaymentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static final RowMapper<RechargeOrder> RECHARGE_MAPPER = (rs, n) -> new RechargeOrder(
            rs.getLong("id"), rs.getString("biz_no"), rs.getLong("user_id"),
            Money.ofCents(rs.getLong("amount_cents")),
            RechargeOrder.Status.valueOf(rs.getString("status")),
            rs.getString("channel"), rs.getString("channel_trade_no"),
            instant(rs, "created_at"), instant(rs, "paid_at"));

    private static final RowMapper<WithdrawRequest> WITHDRAW_MAPPER = (rs, n) -> new WithdrawRequest(
            rs.getLong("id"), rs.getString("biz_no"), rs.getLong("user_id"),
            Money.ofCents(rs.getLong("amount_cents")),
            WithdrawRequest.Status.valueOf(rs.getString("status")),
            rs.getObject("reviewer_id") == null ? null : rs.getLong("reviewer_id"),
            rs.getString("review_comment"),
            instant(rs, "created_at"), instant(rs, "reviewed_at"));

    private static final RowMapper<WalletHold> HOLD_MAPPER = (rs, n) -> new WalletHold(
            rs.getLong("id"), rs.getString("biz_no"), rs.getLong("user_id"),
            Money.ofCents(rs.getLong("amount_cents")),
            WalletHold.Status.valueOf(rs.getString("status")),
            LedgerEntry.RefType.valueOf(rs.getString("ref_type")), rs.getLong("ref_id"),
            instant(rs, "created_at"), instant(rs, "released_at"));

    // ---------- 充值单 ----------

    @Override
    public void insertRecharge(RechargeOrder order, String requestId) {
        jdbc.update("""
                INSERT INTO recharge_order (id, biz_no, user_id, amount_cents, status, channel, request_id, next_attempt_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, NOW(3))
                """, order.id(), order.bizNo(), order.userId(), order.amount().cents(),
                order.status().name(), order.channel(), requestId);
    }

    @Override
    public Optional<RechargeOrder> findRechargeById(long id) {
        return first(jdbc.query("SELECT * FROM recharge_order WHERE id = ?", RECHARGE_MAPPER, id));
    }

    @Override
    public Optional<RechargeOrder> findRechargeByRequest(long userId, String requestId) {
        return first(jdbc.query("SELECT * FROM recharge_order WHERE user_id = ? AND request_id = ?",
                RECHARGE_MAPPER, userId, requestId));
    }

    @Override
    public boolean finishRecharge(long id, String token, RechargeOrder.Status status, String channelTradeNo) {
        return jdbc.update("""
                UPDATE recharge_order
                   SET status = ?, channel_trade_no = ?, paid_at = CASE WHEN ? = 'SUCCEEDED' THEN NOW(3) END,
                       attempt_token = NULL, next_attempt_at = NULL
                 WHERE id = ? AND status = 'PENDING' AND attempt_token = ?
                """, status.name(), channelTradeNo, status.name(), id, token) == 1;
    }

    @Override
    public List<RechargeOrder> listRecharges(long userId, int limit, int offset) {
        return jdbc.query("""
                SELECT * FROM recharge_order WHERE user_id = ?
                 ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?
                """, RECHARGE_MAPPER, userId, limit, offset);
    }

    @Override
    public long countRecharges(long userId) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM recharge_order WHERE user_id = ?", Long.class, userId);
        return n == null ? 0L : n;
    }

    // ---------- 提现申请 ----------

    @Override
    public void insertWithdraw(WithdrawRequest request, String requestId) {
        jdbc.update("""
                INSERT INTO withdraw_request (id, biz_no, user_id, amount_cents, status, request_id)
                VALUES (?, ?, ?, ?, ?, ?)
                """, request.id(), request.bizNo(), request.userId(),
                request.amount().cents(), request.status().name(), requestId);
    }

    @Override
    public Optional<WithdrawRequest> findWithdrawById(long id) {
        return first(jdbc.query("SELECT * FROM withdraw_request WHERE id = ?", WITHDRAW_MAPPER, id));
    }

    @Override
    public Optional<WithdrawRequest> findWithdrawByRequest(long userId, String requestId) {
        return first(jdbc.query("SELECT * FROM withdraw_request WHERE user_id = ? AND request_id = ?",
                WITHDRAW_MAPPER, userId, requestId));
    }

    @Override
    public boolean beginPayout(long id, long reviewerId, String reviewComment) {
        return jdbc.update("""
                UPDATE withdraw_request
                   SET status = 'PAYING', reviewer_id = ?, review_comment = ?, reviewed_at = NOW(3),
                       next_attempt_at = NOW(3)
                 WHERE id = ? AND status = 'PENDING'
                """, reviewerId, reviewComment, id) == 1;
    }

    @Override
    public boolean finishPayout(long id, String token, WithdrawRequest.Status status, String channelTradeNo) {
        return jdbc.update("""
                UPDATE withdraw_request
                   SET status = ?, channel_trade_no = ?, attempt_token = NULL, next_attempt_at = NULL
                 WHERE id = ? AND status = 'PAYING' AND attempt_token = ?
                """, status.name(), channelTradeNo, id, token) == 1;
    }

    // An expired attempt can be recovered using the same channel order id.
    @Override
    public List<Long> findDue(Work work, int limit) {
        return jdbc.queryForList("""
                SELECT id FROM %s WHERE status = ? AND next_attempt_at <= NOW(3)
                 ORDER BY next_attempt_at, id LIMIT ?
                """.formatted(table(work)), Long.class, processingStatus(work), limit);
    }

    @Override
    public boolean claim(Work work, long id, String token) {
        return jdbc.update("""
                UPDATE %s SET attempt_token = ?, next_attempt_at = TIMESTAMPADD(SECOND, 60, NOW(3))
                 WHERE id = ? AND status = ? AND next_attempt_at <= NOW(3)
                """.formatted(table(work)), token, id, processingStatus(work)) == 1;
    }

    @Override
    public void retry(Work work, long id, String token) {
        jdbc.update("""
                UPDATE %s SET attempt_token = NULL, next_attempt_at = TIMESTAMPADD(SECOND, 30, NOW(3))
                 WHERE id = ? AND status = ? AND attempt_token = ?
                """.formatted(table(work)), id, processingStatus(work), token);
    }

    private static String table(Work work) {
        return work == Work.RECHARGE ? "recharge_order" : "withdraw_request";
    }

    private static String processingStatus(Work work) {
        return work == Work.RECHARGE ? "PENDING" : "PAYING";
    }

    @Override
    public boolean casWithdrawStatus(long id, WithdrawRequest.Status from, WithdrawRequest.Status to,
                                     Long reviewerId, String reviewComment) {
        // 超时取消场景 reviewerId/comment 可为 null；显式 setNull 避免驱动按未知类型绑定。
        return jdbc.update(connection -> {
            var ps = connection.prepareStatement("""
                    UPDATE withdraw_request
                       SET status = ?, reviewer_id = ?, review_comment = ?, reviewed_at = NOW(3)
                     WHERE id = ? AND status = ?
                    """);
            ps.setString(1, to.name());
            if (reviewerId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, reviewerId);
            }
            if (reviewComment == null) {
                ps.setNull(3, java.sql.Types.VARCHAR);
            } else {
                ps.setString(3, reviewComment);
            }
            ps.setLong(4, id);
            ps.setString(5, from.name());
            return ps;
        }) == 1;
    }

    @Override
    public List<WithdrawRequest> listWithdrawsByUser(long userId, int limit, int offset) {
        return jdbc.query("""
                SELECT * FROM withdraw_request WHERE user_id = ?
                 ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?
                """, WITHDRAW_MAPPER, userId, limit, offset);
    }

    @Override
    public long countWithdrawsByUser(long userId) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM withdraw_request WHERE user_id = ?", Long.class, userId);
        return n == null ? 0L : n;
    }

    @Override
    public List<WithdrawRequest> listWithdrawsByStatus(WithdrawRequest.Status status, int limit) {
        if (status == null) {
            return jdbc.query("SELECT * FROM withdraw_request ORDER BY id DESC LIMIT ?", WITHDRAW_MAPPER, limit);
        }
        return jdbc.query("""
                SELECT * FROM withdraw_request WHERE status = ?
                 ORDER BY created_at, id LIMIT ?
                """, WITHDRAW_MAPPER, status.name(), limit);
    }

    @Override
    public List<WithdrawRequest> listPendingCreatedBefore(Instant cutoff, int limit) {
        return jdbc.query("""
                SELECT * FROM withdraw_request WHERE status = 'PENDING' AND created_at < ?
                 ORDER BY created_at, id LIMIT ?
                """, WITHDRAW_MAPPER, Timestamp.from(cutoff), limit);
    }

    // ---------- 冻结记录 ----------

    @Override
    public void insertHold(WalletHold hold) {
        jdbc.update("""
                INSERT INTO wallet_hold (id, biz_no, user_id, amount_cents, status, ref_type, ref_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, hold.id(), hold.bizNo(), hold.userId(), hold.amount().cents(),
                hold.status().name(), hold.refType().name(), hold.refId());
    }

    @Override
    public Optional<WalletHold> findHoldByRef(LedgerEntry.RefType refType, long refId) {
        return first(jdbc.query("""
                SELECT * FROM wallet_hold WHERE ref_type = ? AND ref_id = ?
                 ORDER BY id DESC LIMIT 1
                """, HOLD_MAPPER, refType.name(), refId));
    }

    @Override
    public boolean casHoldStatus(long id, WalletHold.Status from, WalletHold.Status to) {
        return jdbc.update("""
                UPDATE wallet_hold SET status = ?, released_at = NOW(3)
                 WHERE id = ? AND status = ?
                """, to.name(), id, from.name()) == 1;
    }

    private static <T> Optional<T> first(List<T> rows) {
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
}
