package com.peergrab.core.service.trade;

import com.peergrab.core.integration.payment.PayoutGateway;
import com.peergrab.core.model.payment.WalletHold;
import com.peergrab.core.model.payment.WithdrawRequest;
import com.peergrab.core.model.payment.WithdrawRequest.Status;
import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.core.model.wallet.WalletAccount;
import com.peergrab.core.repository.payment.PaymentRepository;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

/** Reserve the payout before calling the channel, then apply its receipt and wallet entries together. */
@Service
public class ApproveWithdrawService {

    private final PaymentRepository payments;
    private final WalletRepository wallets;
    private final PayoutGateway payoutGateway;
    private final SnowflakeIdGenerator ids;
    private final TradeTransactions transactions;

    public ApproveWithdrawService(PaymentRepository payments, WalletRepository wallets,
                                  PayoutGateway payoutGateway, SnowflakeIdGenerator ids,
                                  TradeTransactions transactions) {
        this.payments = payments;
        this.wallets = wallets;
        this.payoutGateway = payoutGateway;
        this.ids = ids;
        this.transactions = transactions;
    }

    public record Result(long withdrawId, String status) {}

    public Result approve(long reviewerId, long withdrawId, String comment) {
        PaymentWallets.requireOutsideTransaction();
        if (comment != null && comment.length() > 255) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "审核意见最长 255 字符");
        }
        WithdrawRequest request = read(withdrawId);
        if (request.pending()) {
            // Reject/expiry compete for the same PENDING row. Only the winner may start payout.
            WithdrawRequest pending = request;
            WalletDeadlockRetry.execute(() -> transactions.funds(status -> {
                if (payments.beginPayout(withdrawId, reviewerId, comment)) {
                    requireHold(payments, pending);
                }
                return null;
            }));
            request = read(withdrawId);
        }
        if (request.status() == Status.REJECTED || request.status() == Status.CANCELLED) {
            throw new BizException(ErrorCode.WITHDRAW_NOT_PENDING, "status=" + request.status());
        }
        return new Result(withdrawId, request.status().name());
    }

    public void recover(long withdrawId) {
        PaymentWallets.requireOutsideTransaction();
        process(read(withdrawId));
    }

    private WithdrawRequest read(long id) {
        return payments.findWithdrawById(id)
                .orElseThrow(() -> new BizException(ErrorCode.WITHDRAW_NOT_FOUND, "id=" + id));
    }

    private void process(WithdrawRequest request) {
        String token = UUID.randomUUID().toString();
        var work = PaymentRepository.Work.PAYOUT;
        if (request.status() != Status.PAYING || !payments.claim(work, request.id(), token)) return;
        try {
            WalletHold hold = requireHold(payments, request);
            WalletAccount user = wallets.findByOwner(request.userId(), AccountType.USER)
                    .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND, "user=" + request.userId()));
            WalletAccount platform = PaymentWallets.requirePlatform(wallets);
            if (user.frozen().compareTo(request.amount()) < 0) {
                throw new BizException(ErrorCode.HOLD_NOT_FOUND, "冻结余额不足 withdrawId=" + request.id());
            }
            PayoutGateway.PayoutResult payout = payoutGateway.payout(
                    new PayoutGateway.PayoutCommand(request.id(), request.userId(), request.amount()));
            WalletDeadlockRetry.execute(() -> transactions.funds(status -> {
                applyReceipt(request, hold, user, platform, token, payout);
                return null;
            }));
        } catch (RuntimeException failure) {
            PaymentWallets.defer(payments, work, request.id(), token, failure);
        }
    }

    private void applyReceipt(WithdrawRequest request, WalletHold hold, WalletAccount user,
                              WalletAccount platform, String token, PayoutGateway.PayoutResult payout) {
        Status terminal = payout.success() ? Status.APPROVED : Status.FAILED;
        if (!payments.finishPayout(request.id(), token, terminal, payout.channelTradeNo())) return;
        if (payout.success()) {
            post(request, user, platform);
        } else if (wallets.casUnfreeze(user.id(), request.amount()) != 1) {
            throw new BizException(ErrorCode.HOLD_NOT_FOUND, "冻结余额不足 withdrawId=" + request.id());
        }
        WalletHold.Status result = payout.success() ? WalletHold.Status.RELEASED : WalletHold.Status.REFUNDED;
        if (!payments.casHoldStatus(hold.id(), WalletHold.Status.HELD, result)) {
            throw new IllegalStateException("提现冻结记录状态已变化 withdrawId=" + request.id());
        }
    }

    private void post(WithdrawRequest request, WalletAccount user, WalletAccount platform) {
        Map<Long, WalletAccount> locked = wallets.lockAccountsInOrder(user.id(), platform.id());
        WalletAccount lockedUser = locked.get(user.id());
        WalletAccount lockedPlatform = locked.get(platform.id());
        if (lockedUser == null || lockedPlatform == null) {
            throw new BizException(ErrorCode.ACCOUNT_NOT_FOUND, "支付账户缺失");
        }
        Money amount = request.amount();
        if (wallets.casSettleHold(user.id(), amount) != 1 || wallets.casCredit(platform.id(), amount) != 1) {
            throw new IllegalStateException("提现出账失败 withdrawId=" + request.id());
        }
        String bizNo = "withdraw:" + request.id();
        wallets.insertLedger(new LedgerEntry(ids.nextId(), bizNo, user.id(),
                request.userId(), LedgerEntry.Direction.DEBIT, amount,
                Money.ofCents(lockedUser.total().cents() - amount.cents()), lockedUser.version() + 1,
                LedgerEntry.RefType.WITHDRAW, request.id()));
        wallets.insertLedger(new LedgerEntry(ids.nextId(), bizNo, platform.id(),
                request.userId(), LedgerEntry.Direction.CREDIT, amount,
                Money.ofCents(lockedPlatform.total().cents() + amount.cents()), lockedPlatform.version() + 1,
                LedgerEntry.RefType.WITHDRAW, request.id()));
    }

    static WalletHold requireHold(PaymentRepository payments, WithdrawRequest request) {
        return payments.findHoldByRef(LedgerEntry.RefType.WITHDRAW, request.id())
                .filter(hold -> hold.held() && hold.userId() == request.userId()
                        && hold.amount().equals(request.amount()))
                .orElseThrow(() -> new BizException(ErrorCode.HOLD_NOT_FOUND, "withdrawId=" + request.id()));
    }
}
