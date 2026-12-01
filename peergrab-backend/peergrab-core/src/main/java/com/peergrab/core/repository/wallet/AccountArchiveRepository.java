package com.peergrab.core.repository.wallet;

import com.peergrab.core.model.wallet.AccountType;

import java.time.Instant;
import java.util.List;

/**
 * 钱包账户归档端口：终态任务的订单级系统账户（ESCROW/COMMISSION）零余额且托管单已闭环后，
 * 把快照行搬进 {@code wallet_account_archive} 并删除源行，控制 {@code wallet_account} 行数。
 *
 * <p>流水 {@code wallet_ledger} 与托管单 {@code escrow_order} 不归档——它们是审计与对账事实。
 * 实现必须在调用方事务内工作：先 {@link #lockArchiveCandidates} 用
 * {@code SELECT ... FOR UPDATE SKIP LOCKED} 锁住候选行，再 {@link #archive} 插入并删除，
 * 避免"查完余额后被并发入账"导致归档了非零账户。</p>
 */
public interface AccountArchiveRepository {

    record ArchivedAccount(long id, long ownerId, AccountType ownerType,
                           long availableCents, long frozenCents, long version,
                           Instant createdAt) {}

    /** 锁住一批满足条件的账户（必须在事务内调用）。 */
    List<ArchivedAccount> lockArchiveCandidates(int olderThanDays, int limit);

    /** 插入归档并删除源行，返回实际归档数量（同事务内调用）。 */
    int archive(List<ArchivedAccount> accounts, String reason);
}
