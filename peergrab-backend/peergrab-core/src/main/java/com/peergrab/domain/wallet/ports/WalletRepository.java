package com.peergrab.domain.wallet.ports;

import com.peergrab.domain.wallet.model.AccountType;
import com.peergrab.domain.wallet.model.EscrowOrder;
import com.peergrab.domain.wallet.model.LedgerEntry;
import com.peergrab.domain.wallet.model.WalletAccount;
import com.peergrab.shared.Money;

import java.util.Optional;
import java.util.Map;
import java.util.List;

public interface WalletRepository {

    /** Owner lookup batch used by settlement to avoid one round trip per account. */
    record OwnerRef(long ownerId, AccountType type) {}

    /**
     * A balance transition prepared after the participating rows have been locked.
     *
     * The expected values are included in the write predicate as a final guard
     * against a stale in-memory batch.  A batch must aggregate all legs for one
     * account into one transition; the version therefore advances by the number
     * of ledger rows that the batch will append for that account.
     */
    record AccountUpdate(long accountId, long expectedAvailableCents, long availableCents,
                         long expectedVersion, long version) {}

    Map<OwnerRef, WalletAccount> findByOwners(List<OwnerRef> owners);

    Optional<WalletAccount> findByOwner(long ownerId, AccountType type);

    /**
     * 确保某个 owner 存在指定类型账户，返回已存在或新建的账户。
     *
     * <p>USER 账户用于用户余额；ESCROW/COMMISSION 账户的 ownerId 是 errandId，
     * 每个任务一对独立系统账户，避免所有资金动作争用同一行。开通只写零余额账户，
     * 不改变任何余额或流水；重复调用/并发调用由 uk_owner 唯一约束保证幂等。</p>
     */
    WalletAccount ensureAccount(long ownerId, AccountType type);

    /**
     * 确保某个用户存在自己的 USER 钱包账户。
     *
     * <p>没有账户的身份一旦抢单成功，结算时找不到收款账户就会让任务永久卡在 DELIVERED。
     * 因此抢单/结算/退款/仲裁在触碰用户账户前统一调用本方法幂等开通；
     * 开通只写一条零余额账户行，不改变任何余额或流水。</p>
     */
    void ensureUserAccount(long userId);

    Optional<WalletAccount> findById(long accountId);

    /**
     * 在当前数据库事务中按账户 ID 升序锁定全部参与账户，返回锁内最新余额和版本。
     * 后续余额 CAS 与流水写入必须在同一事务内完成；统一顺序避免系统户与用户户反向等待。
     */
    Map<Long, WalletAccount> lockAccountsInOrder(long... accountIds);

    /**
     * 带条件的 CAS 转出：available -= amount，条件是 available >= amount。
     * 普通 SELECT 后不能直接按旧值 UPDATE；资金过账先 FOR UPDATE 锁定账户，
     * 这里仍保留数据库条件校验作为余额下限的最后防线。
     *
     * P3 修正：原名 casFreeze 且同时写 frozen，那是"预授权"语义。
     * 本项目的托管是资金真实转移，钱必须离开付款方账户，否则同一笔钱被记两次。
     *
     * @return 影响行数，0 表示余额不足或并发冲突
     */
    int casDebit(long accountId, Money amount);

    /** 贷记到目标账户（托管账户收款 / 跑腿收款 / 佣金入账） */
    int casCredit(long accountId, Money amount);

    /**
     * 冻结：available -> frozen，账户总额不变（提现申请预授权）。
     * 不写流水、不推进 version：version 只随"总额变化的记账动作"推进，
     * 因此 USER_SNAPSHOT 仍可按 "available+frozen == 最新流水 balance_after" 校验。
     *
     * @return 影响行数；0 表示可用余额不足或并发冲突
     */
    int casFreeze(long accountId, Money amount);

    /** 解冻：frozen -> available，账户总额不变（提现被拒 / 超时取消）。 */
    int casUnfreeze(long accountId, Money amount);

    /**
     * 提现放款：frozen -= amount，version+1。账户总额减少，必须与平台户 casCredit
     * 以及一借一贷两腿流水在同一个事务内完成。
     *
     * @return 影响行数；0 表示冻结余额不足（并发重复放款的失败方）
     */
    int casSettleHold(long accountId, Money amount);

    /** Apply all locked account transitions in one JDBC batch. */
    void applyAccountUpdates(List<AccountUpdate> updates);

    /** 写流水。bizNo + direction + account 唯一索引冲突时抛异常，代表重复请求 */
    void insertLedger(LedgerEntry entry);

    /** Insert a balanced batch of ledger facts in one JDBC batch. */
    void insertLedgerBatch(List<LedgerEntry> entries);

    void insertEscrow(EscrowOrder order);

    boolean escrowExists(long campusId, long errandId);

    Optional<EscrowOrder> findEscrowByErrandId(long campusId, long errandId);

    /**
     * 托管单状态 CAS：HELD -> RELEASED/REFUNDED。
     * 条件里带 expectedStatus 是并发结算的第一道闸门——
     * 两个线程同时结算，只有一个能把 HELD 改掉，另一个 affectedRows=0。
     */
    int casEscrowStatus(long campusId, long errandId, EscrowOrder.EscrowStatus from, EscrowOrder.EscrowStatus to);

    /** 幂等判定：该 bizNo 是否已有流水。用于事务消息回查与重复请求识别 */
    boolean ledgerExists(String bizNo);
}
