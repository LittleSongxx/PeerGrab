package com.peergrab.core.service.trade;

import com.peergrab.shared.Result;

import com.peergrab.core.model.payment.WalletHold;
import com.peergrab.core.model.payment.WithdrawRequest;
import com.peergrab.core.repository.payment.PaymentRepository;
import com.peergrab.core.integration.payment.PayoutGateway;
import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.core.model.wallet.WalletAccount;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.util.Map;

/**
 * 管理员审核通过提现：冻结余额转出到 PLATFORM 运营户。
 *
 * <p>一个本地事务完成：提现单 PENDING -> APPROVED（CAS，幂等防止重复审核）、
 * 用户 frozen -= amount（version+1）、PLATFORM available += amount、
 * 一借一贷两腿流水（biz_no {@code withdraw:{withdrawId}}，唯一索引兜底），
 * 最后 HELD -> RELEASED。重复审批只会看到 APPROVED 并幂等返回，不会再动钱。</p>
 *
 * <p>Mock 出款调用在数据库事务之外同步返回成功；真实渠道应改为异步回调，
 * 并把失败补偿交给 outbox/对账，而不是在事务内等待外部 IO。</p>
 */
@Service
public class ApproveWithdrawService {

    private static final Logger log = LoggerFactory.getLogger(ApproveWithdrawService.class);

    private final PaymentRepository payments;
    private final WalletRepository wallets;
    private final PayoutGateway payoutGateway;
    private final SnowflakeIdGenerator idGenerator;
    private final TransactionOperations transaction;

    @Autowired
    public ApproveWithdrawService(PaymentRepository payments, WalletRepository wallets,
                                  PayoutGateway payoutGateway, SnowflakeIdGenerator idGenerator,
                                  TransactionOperations transaction) {
        this.payments = payments;
        this.wallets = wallets;
        this.payoutGateway = payoutGateway;
        this.idGenerator = idGenerator;
        this.transaction = transaction;
    }

    public record Result(long withdrawId, String status) {}

    public Result approve(long reviewerId, long withdrawId, String comment) {
        WithdrawRequest request = payments.findWithdrawById(withdrawId)
                .orElseThrow(() -> new BizException(ErrorCode.WITHDRAW_NOT_FOUND, "id=" + withdrawId));
        if (request.status() == WithdrawRequest.Status.APPROVED) {
            return new Result(withdrawId, WithdrawRequest.Status.APPROVED.name());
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
        WalletAccount platform = PaymentWallets.requirePlatform(wallets);

        // Mock 出款：同步成功。真实渠道改为异步回调 + outbox 补偿。
        PayoutGateway.PayoutResult payout = payoutGateway.payout(
                new PayoutGateway.PayoutCommand(withdrawId, request.userId(), request.amount()));
        if (!payout.success()) {
            throw new BizException(ErrorCode.PAYMENT_FAILED, payout.failureReason());
        }

        boolean applied = Boolean.TRUE.equals(transaction.execute(status -> {
            if (!payments.casWithdrawStatus(withdrawId, WithdrawRequest.Status.PENDING,
                    WithdrawRequest.Status.APPROVED, reviewerId, comment)) {
                // 并发的另一次审核已经推进了状态；回滚本事务并按幂等回读处理。
                status.setRollbackOnly();
                return false;
            }
            Map<Long, WalletAccount> locked = wallets.lockAccountsInOrder(user.id(), platform.id());
            WalletAccount lockedUser = locked.get(user.id());
            WalletAccount lockedPlatform = locked.get(platform.id());
            if (lockedUser == null || lockedPlatform == null) {
                throw new BizException(ErrorCode.ACCOUNT_NOT_FOUND, "支付账户缺失");
            }
            Money amount = request.amount();
            if (lockedUser.frozen().compareTo(amount) < 0
                    || wallets.casSettleHold(user.id(), amount) != 1) {
                throw new BizException(ErrorCode.WITHDRAW_NOT_PENDING,
                        "冻结余额不足 frozen=" + lockedUser.frozen() + " required=" + amount);
            }
            if (wallets.casCredit(platform.id(), amount) != 1) {
                throw new BizException(ErrorCode.ACCOUNT_NOT_FOUND, "PLATFORM 账户缺失");
            }
            long userTotalAfter = lockedUser.total().cents() - amount.cents();
            long platformTotalAfter = lockedPlatform.total().cents() + amount.cents();
            String bizNo = "withdraw:" + withdrawId;
            wallets.insertLedger(new LedgerEntry(idGenerator.nextId(), bizNo, user.id(),
                    request.userId(), LedgerEntry.Direction.DEBIT, amount,
                    Money.ofCents(userTotalAfter), lockedUser.version() + 1,
                    LedgerEntry.RefType.WITHDRAW, withdrawId));
            wallets.insertLedger(new LedgerEntry(idGenerator.nextId(), bizNo, platform.id(),
                    request.userId(), LedgerEntry.Direction.CREDIT, amount,
                    Money.ofCents(platformTotalAfter), lockedPlatform.version() + 1,
                    LedgerEntry.RefType.WITHDRAW, withdrawId));
            if (!payments.casHoldStatus(hold.id(), WalletHold.Status.HELD, WalletHold.Status.RELEASED)) {
                throw new IllegalStateException("提现冻结记录状态已变化 withdrawId=" + withdrawId);
            }
            return true;
        }));
        if (!applied) {
            WithdrawRequest latest = payments.findWithdrawById(withdrawId)
                    .orElseThrow(() -> new BizException(ErrorCode.WITHDRAW_NOT_FOUND, "id=" + withdrawId));
            if (latest.status() == WithdrawRequest.Status.APPROVED) {
                log.info("提现审核并发收敛为已通过 withdrawId={} reviewerId={}", withdrawId, reviewerId);
                return new Result(withdrawId, WithdrawRequest.Status.APPROVED.name());
            }
            throw new BizException(ErrorCode.WITHDRAW_NOT_PENDING, "status=" + latest.status());
        }
        log.info("提现审核通过 withdrawId={} userId={} amountCents={} reviewerId={}",
                withdrawId, request.userId(), request.amount().cents(), reviewerId);
        return new Result(withdrawId, WithdrawRequest.Status.APPROVED.name());
    }
}
