package com.peergrab.domain.payment.ports;

import com.peergrab.domain.payment.model.RechargeOrder;
import com.peergrab.domain.payment.model.WalletHold;
import com.peergrab.domain.payment.model.WithdrawRequest;
import com.peergrab.domain.wallet.model.LedgerEntry;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 支付/提现持久化端口。
 *
 * <p>所有金额变动所在的数据库事务由应用层持有：本端口只做写入，不自己开事务。
 * 终态迁移全部使用带 from 条件的 CAS（affectedRows 判定），
 * 并发重复审核只有一个请求能成功，其余按幂等回读处理。</p>
 */
public interface PaymentRepository {

    // ---------- 充值单 ----------

    void insertRecharge(RechargeOrder order);

    Optional<RechargeOrder> findRechargeById(long id);

    Optional<RechargeOrder> findRechargeByBizNo(String bizNo);

    boolean markRechargeSucceeded(long id, String channelTradeNo);

    boolean markRechargeFailed(long id);

    List<RechargeOrder> listRecharges(long userId, int limit, int offset);

    long countRecharges(long userId);

    // ---------- 提现申请 ----------

    void insertWithdraw(WithdrawRequest request);

    Optional<WithdrawRequest> findWithdrawById(long id);

    Optional<WithdrawRequest> findWithdrawByBizNo(String bizNo);

    /** PENDING -> APPROVED / REJECTED / CANCELLED；只有 PENDING 行能被更新。 */
    boolean casWithdrawStatus(long id, WithdrawRequest.Status from, WithdrawRequest.Status to,
                              Long reviewerId, String reviewComment);

    List<WithdrawRequest> listWithdrawsByUser(long userId, int limit, int offset);

    long countWithdrawsByUser(long userId);

    List<WithdrawRequest> listWithdrawsByStatus(WithdrawRequest.Status status, int limit);

    /** 超时未审核的 PENDING 申请，按创建时间升序供清理 job 逐条取消。 */
    List<WithdrawRequest> listPendingCreatedBefore(Instant cutoff, int limit);

    // ---------- 冻结记录 ----------

    void insertHold(WalletHold hold);

    Optional<WalletHold> findHoldByRef(LedgerEntry.RefType refType, long refId);

    /** HELD -> RELEASED / REFUNDED；token 是状态本身，重复推进返回 false。 */
    boolean casHoldStatus(long id, WalletHold.Status from, WalletHold.Status to);
}
