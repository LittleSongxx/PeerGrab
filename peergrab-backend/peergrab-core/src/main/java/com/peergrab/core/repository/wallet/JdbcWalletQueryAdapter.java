package com.peergrab.core.repository.wallet;

import com.peergrab.core.model.wallet.WalletLedgerView;

import com.peergrab.core.model.wallet.WalletBalanceView;

import com.peergrab.core.repository.wallet.WalletQueryRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class JdbcWalletQueryAdapter implements WalletQueryRepository {

    private final JdbcTemplate jdbc;

    public JdbcWalletQueryAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<WalletBalanceView> findBalance(long ownerId) {
        List<WalletBalanceView> list = jdbc.query("""
                SELECT available, frozen FROM wallet_account
                 WHERE owner_id = ? AND owner_type = 'USER'
                """, (rs, n) -> new WalletBalanceView(rs.getLong("available"), rs.getLong("frozen")), ownerId);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    @Override
    public List<WalletLedgerView> ledger(long ownerId, int page, int size) {
        // user_id 是流水归属人（比如托管流水归属发单人），不是账户 owner——
        // 用 account_id 关联会漏掉"发单人名下的托管借"这类流水。
        // 同时返回 account_type，让前端区分"个人钱包动作"与"平台托管/佣金账户动作"。
        return jdbc.query("""
                SELECT l.id, l.created_at, l.direction, l.amount, l.ref_type, l.ref_id, l.biz_no,
                       COALESCE(a.owner_type, 'UNKNOWN') AS owner_type
                  FROM wallet_ledger l
                  LEFT JOIN wallet_account a ON a.id = l.account_id
                 WHERE l.user_id = ?
                 ORDER BY l.created_at DESC, l.id DESC
                 LIMIT ? OFFSET ?
                """, (rs, n) -> mapLedger(rs),
                ownerId, size, (long) page * size);
    }

    @Override
    public List<WalletLedgerView> ledgerByCursor(long ownerId, Instant beforeCreatedAt, Long beforeId, int size) {
        if (beforeCreatedAt == null || beforeId == null) {
            return jdbc.query("""
                    SELECT l.id, l.created_at, l.direction, l.amount, l.ref_type, l.ref_id, l.biz_no,
                           COALESCE(a.owner_type, 'UNKNOWN') AS owner_type
                      FROM wallet_ledger l
                      LEFT JOIN wallet_account a ON a.id = l.account_id
                     WHERE l.user_id = ?
                     ORDER BY l.created_at DESC, l.id DESC
                     LIMIT ?
                    """, (rs, n) -> mapLedger(rs), ownerId, size);
        }
        Timestamp before = Timestamp.from(beforeCreatedAt);
        return jdbc.query("""
                SELECT l.id, l.created_at, l.direction, l.amount, l.ref_type, l.ref_id, l.biz_no,
                       COALESCE(a.owner_type, 'UNKNOWN') AS owner_type
                  FROM wallet_ledger l
                  LEFT JOIN wallet_account a ON a.id = l.account_id
                 WHERE l.user_id = ?
                   AND (l.created_at < ? OR (l.created_at = ? AND l.id < ?))
                 ORDER BY l.created_at DESC, l.id DESC
                 LIMIT ?
                """, (rs, n) -> mapLedger(rs), ownerId, before, before, beforeId, size);
    }

    private static WalletLedgerView mapLedger(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new WalletLedgerView(rs.getLong("id"), rs.getTimestamp("created_at").toInstant(),
                rs.getString("direction"), rs.getLong("amount"), rs.getString("ref_type"),
                rs.getLong("ref_id"), rs.getString("biz_no"), rs.getString("owner_type"));
    }
}
