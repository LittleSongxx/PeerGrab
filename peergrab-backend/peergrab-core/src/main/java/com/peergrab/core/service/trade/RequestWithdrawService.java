package com.peergrab.core.service.trade;

import com.peergrab.core.model.payment.WalletHold;
import com.peergrab.core.model.payment.WithdrawRequest;
import com.peergrab.core.repository.payment.PaymentRepository;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.core.model.wallet.WalletAccount;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * 提现申请：可用余额 -> 冻结余额（frozen），并写一条 HELD 的 wallet_hold。
 *
 * <p>冻结不写账本流水（账户总额不变），因此不会破坏 USER_SNAPSHOT 的
 * "总额 == 最新流水 balance_after" 口径；frozen 与 HELD 记录的对应关系由对账 L4 校验。
 * 同一 requestId 重试返回已有申请，不会重复冻结。</p>
 */
@Service
public class RequestWithdrawService {

    private final PaymentRepository payments;
    private final WalletRepository wallets;
    private final SnowflakeIdGenerator idGenerator;
    private final TradeTransactions transactions;
    private final int minCents;

    @Autowired
    public RequestWithdrawService(PaymentRepository payments,
                                  WalletRepository wallets,
                                  SnowflakeIdGenerator idGenerator,
                                  TradeTransactions transactions,
                                  @Value("${peergrab.payment.withdraw-min-cents:100}") int minCents) {
        if (minCents < 1) {
            throw new IllegalArgumentException("提现最小金额配置非法");
        }
        this.payments = payments;
        this.wallets = wallets;
        this.idGenerator = idGenerator;
        this.transactions = transactions;
        this.minCents = minCents;
    }

    public record Result(long withdrawId, String bizNo, long amountCents, String status) {}

    public Result request(long userId, long amountCents, String requestId) {
        PaymentWallets.requireOutsideTransaction();
        String key = PaymentWallets.requireRequestId(userId, amountCents, requestId);
        Optional<WithdrawRequest> existing = payments.findWithdrawByRequest(userId, key);
        if (existing.isPresent()) return replay(existing.get(), userId, amountCents);
        if (amountCents < minCents) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "提现金额不能小于 " + minCents + " 分");
        }
        long withdrawId = idGenerator.nextId();
        Money amount = Money.ofCents(amountCents);
        WithdrawRequest request = WithdrawRequest.pending(withdrawId,
                "withdraw:" + withdrawId,
                userId, amount, Instant.now());
        WalletHold hold = WalletHold.held(idGenerator.nextId(),
                "hold:withdraw:" + withdrawId, userId, amount,
                LedgerEntry.RefType.WITHDRAW, withdrawId, Instant.now());
        // 账户幂等开通放在事务外，避免 ODKU 的 X 锁破坏后续 lockAccountsInOrder 顺序。
        WalletAccount user = PaymentWallets.requireUser(wallets, userId);
        try {
            WalletDeadlockRetry.execute(() -> transactions.funds(status -> {
                // Claim this user's key before the wallet lock and balance check.
                // A racing retry must resolve the original order even after it froze the balance.
                payments.insertWithdraw(request, key);
                Map<Long, WalletAccount> locked = wallets.lockAccountsInOrder(user.id());
                WalletAccount lockedUser = locked.get(user.id());
                if (lockedUser == null) {
                    throw new BizException(ErrorCode.ACCOUNT_NOT_FOUND, "USER 账户缺失 userId=" + userId);
                }
                if (lockedUser.available().compareTo(amount) < 0
                        || wallets.casFreeze(user.id(), amount) != 1) {
                    throw new BizException(ErrorCode.WITHDRAW_INSUFFICIENT,
                            "available=" + lockedUser.available() + " required=" + amount);
                }
                payments.insertHold(hold);
                return null;
            }));
        } catch (DuplicateKeyException raced) {
            WithdrawRequest committed = payments.findWithdrawByRequest(userId, key).orElseThrow(() -> raced);
            return replay(committed, userId, amountCents);
        }
        return toResult(request);
    }

    private static Result replay(WithdrawRequest request, long userId, long amountCents) {
        PaymentWallets.requireSameRequest(request.userId(), request.amount().cents(), userId, amountCents);
        return toResult(request);
    }

    private static Result toResult(WithdrawRequest request) {
        return new Result(request.id(), request.bizNo(), request.amount().cents(),
                request.status().name());
    }
}
