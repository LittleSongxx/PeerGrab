package com.peergrab.core.service.trade;

import com.peergrab.core.model.wallet.LedgerEntry;

import com.peergrab.core.model.payment.WalletHold;
import com.peergrab.core.model.payment.WithdrawRequest;
import com.peergrab.core.repository.payment.PaymentRepository;
import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.WalletAccount;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

/**
 * 超时未审核的提现申请清理：PENDING -> CANCELLED，冻结余额退回 available。
 *
 * <p>每条申请单独一个事务：状态 CAS 成功后才解冻、推进冻结记录；
 * 单条失败（如账户缺失）只告警并留到下一轮，不影响其它申请。
 * 该 job 与管理员审核并发时由状态 CAS 收敛，重复执行不会重复解冻。</p>
 */
@Service
public class ExpirePendingWithdrawService {

    private static final Logger log = LoggerFactory.getLogger(ExpirePendingWithdrawService.class);
    private static final String EXPIRE_COMMENT = "超时未审核自动取消并解冻";

    private final PaymentRepository payments;
    private final WalletRepository wallets;
    private final TransactionOperations transaction;

    @Autowired
    public ExpirePendingWithdrawService(PaymentRepository payments, WalletRepository wallets,
                                        TransactionOperations transaction) {
        this.payments = payments;
        this.wallets = wallets;
        this.transaction = transaction;
    }

    /** @return 本轮成功取消并解冻的数量 */
    public int expireOlderThan(int days, int limit) {
        if (days < 1 || limit < 1) {
            throw new IllegalArgumentException("提现过期天数与批次必须为正");
        }
        Instant cutoff = Instant.now().minus(days, ChronoUnit.DAYS);
        List<WithdrawRequest> stale = payments.listPendingCreatedBefore(cutoff, limit);
        int expired = 0;
        for (WithdrawRequest request : stale) {
            try {
                Boolean applied = transaction.execute(status -> {
                    if (!payments.casWithdrawStatus(request.id(), WithdrawRequest.Status.PENDING,
                            WithdrawRequest.Status.CANCELLED, null, EXPIRE_COMMENT)) {
                        status.setRollbackOnly();
                        return false;
                    }
                    WalletAccount user = wallets.findByOwner(request.userId(), AccountType.USER)
                            .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                                    "USER 账户缺失 userId=" + request.userId()));
                    Map<Long, WalletAccount> locked = wallets.lockAccountsInOrder(user.id());
                    WalletAccount lockedUser = locked.get(user.id());
                    if (lockedUser == null) {
                        throw new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                                "USER 账户缺失 userId=" + request.userId());
                    }
                    if (lockedUser.frozen().compareTo(request.amount()) < 0
                            || wallets.casUnfreeze(user.id(), request.amount()) != 1) {
                        throw new BizException(ErrorCode.HOLD_NOT_FOUND,
                                "冻结余额不足 withdrawId=" + request.id());
                    }
                    payments.findHoldByRef(com.peergrab.core.model.wallet.LedgerEntry.RefType.WITHDRAW,
                                    request.id())
                            .filter(hold -> hold.held() && hold.amount().equals(request.amount()))
                            .ifPresent(hold -> {
                                if (!payments.casHoldStatus(hold.id(), WalletHold.Status.HELD,
                                        WalletHold.Status.REFUNDED)) {
                                    throw new IllegalStateException(
                                            "冻结记录状态已变化 withdrawId=" + request.id());
                                }
                            });
                    return true;
                });
                if (Boolean.TRUE.equals(applied)) {
                    expired++;
                }
            } catch (RuntimeException e) {
                log.warn("提现申请超时清理失败，保留待下一轮 withdrawId={}", request.id(), e);
            }
        }
        return expired;
    }
}
