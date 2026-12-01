package com.peergrab.core.service.trade;

import com.peergrab.core.model.payment.RechargeOrder;
import com.peergrab.core.integration.payment.PaymentGateway;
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
import java.util.List;
import java.util.UUID;

/**
 * Persist the order before charging. The API and worker share the same leased attempt.
 * Posting and marking the order succeeded are one database transaction.
 */
@Service
public class RechargeService {

    private static final String CHANNEL = "MOCK";

    private final PaymentGateway gateway;
    private final PaymentRepository payments;
    private final WalletRepository wallets;
    private final SnowflakeIdGenerator idGenerator;
    private final TradeTransactions transactions;
    private final int minCents;
    private final int maxCents;

    @Autowired
    public RechargeService(PaymentGateway gateway,
                           PaymentRepository payments,
                           WalletRepository wallets,
                           SnowflakeIdGenerator idGenerator,
                           TradeTransactions transactions,
                           @Value("${peergrab.payment.recharge-min-cents:100}") int minCents,
                           @Value("${peergrab.payment.recharge-max-cents:100000}") int maxCents) {
        if (minCents < 1 || maxCents < minCents) {
            throw new IllegalArgumentException("充值金额区间配置非法");
        }
        this.gateway = gateway;
        this.payments = payments;
        this.wallets = wallets;
        this.idGenerator = idGenerator;
        this.transactions = transactions;
        this.minCents = minCents;
        this.maxCents = maxCents;
    }

    public record Result(long orderId, String bizNo, long amountCents, String status,
                         String channelTradeNo) {}

    public Result recharge(long userId, long amountCents, String requestId) {
        PaymentWallets.requireOutsideTransaction();
        String key = PaymentWallets.requireRequestId(userId, amountCents, requestId);
        RechargeOrder order = payments.findRechargeByRequest(userId, key).orElse(null);
        if (order == null) {
            if (amountCents < minCents || amountCents > maxCents) {
                throw new BizException(ErrorCode.INVALID_ARGUMENT,
                        "充值金额需在 " + minCents + ".." + maxCents + " 分之间");
            }
            long orderId = idGenerator.nextId();
            order = RechargeOrder.pending(orderId, "recharge:" + orderId,
                    userId, Money.ofCents(amountCents), CHANNEL, Instant.now());
            try {
                payments.insertRecharge(order, key);
            } catch (DuplicateKeyException raced) {
                order = payments.findRechargeByRequest(userId, key).orElseThrow(() -> raced);
            }
        }
        PaymentWallets.requireSameRequest(order.userId(), order.amount().cents(), userId, amountCents);
        if (order.status() == RechargeOrder.Status.PENDING) {
            process(order);
            order = read(order.id());
        }
        if (order.status() == RechargeOrder.Status.FAILED) {
            throw new BizException(ErrorCode.PAYMENT_FAILED, "充值单已失败 orderId=" + order.id());
        }
        return new Result(order.id(), order.bizNo(), order.amount().cents(),
                order.status().name(), order.channelTradeNo());
    }

    public void recover(long orderId) {
        PaymentWallets.requireOutsideTransaction();
        process(read(orderId));
    }

    private RechargeOrder read(long orderId) {
        return payments.findRechargeById(orderId)
                .orElseThrow(() -> new BizException(ErrorCode.RECHARGE_NOT_FOUND, "id=" + orderId));
    }

    private void process(RechargeOrder order) {
        String token = UUID.randomUUID().toString();
        var work = PaymentRepository.Work.RECHARGE;
        if (order.status() != RechargeOrder.Status.PENDING || !payments.claim(work, order.id(), token)) return;
        try {
            WalletAccount user = PaymentWallets.requireUser(wallets, order.userId());
            WalletAccount platform = PaymentWallets.requirePlatform(wallets);
            var charged = gateway.charge(
                    new PaymentGateway.ChargeCommand(order.id(), order.userId(), order.amount(), order.channel()));
            var terminal = charged.success() ? RechargeOrder.Status.SUCCEEDED : RechargeOrder.Status.FAILED;
            WalletDeadlockRetry.execute(() -> transactions.funds(status -> {
                if (payments.finishRecharge(order.id(), token, terminal, charged.channelTradeNo())
                        && charged.success()) {
                    WalletPosting.post(wallets, idGenerator, "recharge:" + order.id(),
                            LedgerEntry.RefType.RECHARGE, order.id(),
                            List.of(WalletPosting.Leg.debit(platform.id(), order.userId(), order.amount()),
                                    WalletPosting.Leg.credit(user.id(), order.userId(), order.amount())));
                }
                return null;
            }));
        } catch (RuntimeException failure) {
            PaymentWallets.defer(payments, work, order.id(), token, failure);
        }
    }
}
