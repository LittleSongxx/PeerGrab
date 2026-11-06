package com.peergrab.infrastructure.persistence;

import com.peergrab.domain.wallet.model.AccountType;
import com.peergrab.domain.wallet.ports.AccountArchiveRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;

/**
 * 钱包账户归档的 JDBC 实现（V8 {@code wallet_account_archive}）。
 *
 * <p>候选条件：任务终态（SETTLED/REFUNDED/CANCELLED）超过保留天数 + ESCROW/COMMISSION
 * 账户 available/frozen 均 0 + 托管单不存在 HELD。查询带 {@code FOR UPDATE SKIP LOCKED}，
 * 多 worker 并发不会重复领取；插入归档与删除源行必须在同一个调用方事务里完成。</p>
 */
@Repository
public class JdbcAccountArchiveRepository implements AccountArchiveRepository {

    private static final RowMapper<ArchivedAccount> MAPPER = (rs, n) -> new ArchivedAccount(
            rs.getLong("id"), rs.getLong("owner_id"),
            AccountType.valueOf(rs.getString("owner_type")),
            rs.getLong("available"), rs.getLong("frozen"), rs.getLong("version"),
            rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;

    public JdbcAccountArchiveRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<ArchivedAccount> lockArchiveCandidates(int olderThanDays, int limit) {
        if (olderThanDays < 1) {
            throw new IllegalArgumentException("归档保留天数必须为正");
        }
        if (limit < 1) {
            throw new IllegalArgumentException("归档批次必须为正");
        }
        return jdbc.query("""
                SELECT a.id, a.owner_id, a.owner_type, a.available, a.frozen, a.version, a.created_at
                  FROM wallet_account a
                  JOIN errand e ON e.id = a.owner_id
                 WHERE a.owner_type IN ('ESCROW', 'COMMISSION')
                   AND a.available = 0 AND a.frozen = 0
                   AND e.status IN ('SETTLED', 'REFUNDED', 'CANCELLED')
                   AND e.updated_at < TIMESTAMPADD(DAY, ?, NOW(3))
                   AND NOT EXISTS (SELECT 1 FROM escrow_order esc
                                    WHERE esc.errand_id = a.owner_id AND esc.status = 'HELD')
                   -- 归档只搬快照行、流水永久保留：净额非零的账户删除后会对账失明，必须先结清。
                   AND COALESCE((SELECT SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount
                                                 ELSE -l.amount END)
                                   FROM wallet_ledger l WHERE l.account_id = a.id), 0) = 0
                 ORDER BY a.id
                 LIMIT ? FOR UPDATE SKIP LOCKED
                """, MAPPER, -olderThanDays, limit);
    }

    @Override
    public int archive(List<ArchivedAccount> accounts, String reason) {
        if (accounts == null || accounts.isEmpty()) {
            return 0;
        }
        int archived = 0;
        for (ArchivedAccount account : accounts) {
            jdbc.update("""
                    INSERT INTO wallet_account_archive
                        (id, owner_id, owner_type, available, frozen, version, created_at, archive_reason)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE archive_reason = archive_reason
                    """, account.id(), account.ownerId(), account.ownerType().name(),
                    account.availableCents(), account.frozenCents(), account.version(),
                    Timestamp.from(account.createdAt()), reason);
            // 行已在同一事务里被 FOR UPDATE 锁住；零余额条件仍是最后防线。
            int deleted = jdbc.update("""
                    DELETE FROM wallet_account
                     WHERE id = ? AND available = 0 AND frozen = 0
                    """, account.id());
            if (deleted != 1) {
                throw new IllegalStateException(
                        "归档候选在锁内失去零余额条件 accountId=" + account.id());
            }
            archived++;
        }
        return archived;
    }
}
