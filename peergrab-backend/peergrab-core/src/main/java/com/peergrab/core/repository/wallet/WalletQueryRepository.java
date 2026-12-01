package com.peergrab.core.repository.wallet;

import com.peergrab.core.model.wallet.WalletLedgerView;

import com.peergrab.core.model.wallet.WalletBalanceView;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 钱包只读查询接口，返回余额和流水视图。
 * 余额变更由 WalletRepository 及对应业务 Service 处理。
 */
public interface WalletQueryRepository {

    /** 余额 */
    Optional<WalletBalanceView> findBalance(long ownerId);

    /** 兼容旧客户端的页码分页；深页请使用 ledgerByCursor。 */
    List<WalletLedgerView> ledger(long ownerId, int page, int size);

    /** 按流水归属用户、时间和 ID 游标分页，走 idx_ledger_user_time。 */
    List<WalletLedgerView> ledgerByCursor(long ownerId, Instant beforeCreatedAt, Long beforeId, int size);
}
