package com.peergrab.core.service.trade;

import com.peergrab.shared.Result;

import com.peergrab.core.model.payment.WalletHold;
import com.peergrab.core.model.payment.WithdrawRequest;
import com.peergrab.core.repository.payment.PaymentRepository;
import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.core.model.wallet.WalletAccount;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.util.Map;

/**
 * 管理员拒绝提现：解冻回可用余额，冻结记录 HELD -> REFUNDED。
 *
 * <p>不写账本流水（账户总额不变），只改 available/frozen；重复拒绝按幂等返回。
 * 提现单状态 CAS 与解冻、冻结记录推进在同一个事务里，避免"状态已拒但钱还冻着"。</p>
 */
@Service
public class RejectWithdrawService {

    private static final Logger log = LoggerFactory.getLogger(RejectWithdrawService.class);

    private final PaymentRepository payments;
    private final WalletRepository wallets;
    private final TransactionOperations transaction;

    @Autowired
    public RejectWithdrawService(PaymentRepository payments, WalletRepository wallets,
                                 TransactionOperations transaction) {
        this.payments = payments;
        this.wallets = wallets;
        this.transaction = transaction;
    }

    public record Result(long withdrawId, String status) {}

    public Result reject(long reviewerId, long withdrawId, String comment) {
        WithdrawRequest request = payments.findWithdrawById(withdrawId)
                .orElseThrow(() -> new BizException(ErrorCode.WITHDRAW_NOT_FOUND, "id=" + withdrawId));
        if (request.status() == WithdrawRequest.Status.REJECTED) {
            return new Result(withdrawId, WithdrawRequest.Status.REJECTED.name());
        }
        if (!request.pending()) {
            throw new BizException(ErrorCode.WITHDRAW_NOT_PENDING, "status=" + request.status());
        }
        WalletHold hold = payments.findHoldByRef(LedgerEntry.RefType.WITHDRAW, withdrawId)
                .orElseThrow(() -> new BizException(ErrorCode.HOLD_NOT_FOUND, "withdrawId=" + withdrawId));
        if (!hold.held() || !hold.amount().equals(request.amount())) {
            throw new BizException(ErrorCode.HOLD_NOT_FOUND,
                    "hold status=" + hold.status() + " holdAmount=" + hold.amount());
        }
        WalletAccount user = wallets.findByOwner(request.userId(), AccountType.USER)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                        "USER 账户缺失 userId=" + request.userId()));

        boolean applied = Boolean.TRUE.equals(transaction.execute(status -> {
            if (!payments.casWithdrawStatus(withdrawId, WithdrawRequest.Status.PENDING,
                    WithdrawRequest.Status.REJECTED, reviewerId, comment)) {
                status.setRollbackOnly();
                return false;
            }
            Map<Long, WalletAccount> locked = wallets.lockAccountsInOrder(user.id());
            WalletAccount lockedUser = locked.get(user.id());
            if (lockedUser == null) {
                throw new BizException(ErrorCode.ACCOUNT_NOT_FOUND, "USER 账户缺失 userId=" + request.userId());
            }
            if (lockedUser.frozen().compareTo(request.amount()) < 0
                    || wallets.casUnfreeze(user.id(), request.amount()) != 1) {
                throw new BizException(ErrorCode.HOLD_NOT_FOUND,
                        "冻结余额不足 frozen=" + lockedUser.frozen());
            }
            if (!payments.casHoldStatus(hold.id(), WalletHold.Status.HELD, WalletHold.Status.REFUNDED)) {
                throw new IllegalStateException("提现冻结记录状态已变化 withdrawId=" + withdrawId);
            }
            return true;
        }));
        if (!applied) {
            WithdrawRequest latest = payments.findWithdrawById(withdrawId)
                    .orElseThrow(() -> new BizException(ErrorCode.WITHDRAW_NOT_FOUND, "id=" + withdrawId));
            if (latest.status() == WithdrawRequest.Status.REJECTED) {
                log.info("提现拒绝并发收敛为已拒绝 withdrawId={} reviewerId={}", withdrawId, reviewerId);
                return new Result(withdrawId, WithdrawRequest.Status.REJECTED.name());
            }
            throw new BizException(ErrorCode.WITHDRAW_NOT_PENDING, "status=" + latest.status());
        }
        log.info("提现审核拒绝 withdrawId={} userId={} amountCents={} reviewerId={}",
                withdrawId, request.userId(), request.amount().cents(), reviewerId);
        return new Result(withdrawId, WithdrawRequest.Status.REJECTED.name());
    }
}
