package com.peergrab.core.service.trade;

import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.shared.Result;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 模拟充值：Mock 渠道同步成功，订单直接 SUCCEEDED。
 *
 * <p>账务：借记 PLATFORM 运营户（owner_id=0 / account 1000）、贷记 USER 账户，
 * 两腿共用幂等键 {@code recharge:{orderId}}；同一订单重复执行会在
 * {@code ledgerExists} / {@code wallet_ledger.uk_biz_direction} 处收敛。
 * 客户端重试按 {@code requestId} 归一到订单 {@code biz_no}，不会重复扣平台款。</p>
 *
 * <p>外部支付调用在数据库事务之外；订单先落 PENDING，支付成功后一个本地事务
 * 完成"锁账户 -> 两腿流水 -> 订单 SUCCEEDED"。中途失败订单保持 PENDING，
 * 同一 requestId 重试会补完（Mock 渠道按订单号幂等）。</p>
 */
@Service
public class RechargeService {

    private static final Logger log = LoggerFactory.getLogger(RechargeService.class);
    private static final String CHANNEL = "MOCK";

    private final PaymentGateway gateway;
    private final PaymentRepository payments;
    private final WalletRepository wallets;
    private final SnowflakeIdGenerator idGenerator;
    private final TransactionOperations transaction;
    private final int minCents;
    private final int maxCents;

    @Autowired
    public RechargeService(PaymentGateway gateway,
                           PaymentRepository payments,
                           WalletRepository wallets,
                           SnowflakeIdGenerator idGenerator,
                           TransactionOperations transaction,
                           @Value("${peergrab.payment.recharge-min-cents:100}") int minCents,
                           @Value("${peergrab.payment.recharge-max-cents:100000}") int maxCents) {
        if (minCents < 1 || maxCents < minCents) {
            throw new IllegalArgumentException("充值金额区间配置非法");
        }
        this.gateway = gateway;
        this.payments = payments;
        this.wallets = wallets;
        this.idGenerator = idGenerator;
        this.transaction = transaction;
        this.minCents = minCents;
        this.maxCents = maxCents;
    }

    public record Result(long orderId, String bizNo, long amountCents, String status,
                         String channelTradeNo) {}

    public Result recharge(long userId, long amountCents, String requestId) {
        if (amountCents < minCents || amountCents > maxCents) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT,
                    "充值金额需在 " + minCents + ".." + maxCents + " 分之间");
        }
        if (userId <= 0) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "userId 非法");
        }
        String normalizedRequestId = PaymentWallets.normalizeRequestId(requestId);
        String bizNo = normalizedRequestId == null
                ? null : "recharge-req:" + normalizedRequestId;
        if (bizNo != null) {
            Optional<RechargeOrder> existing = payments.findRechargeByBizNo(bizNo);
            if (existing.isPresent()) {
                return resume(existing.get());
            }
        }
        long orderId = idGenerator.nextId();
        RechargeOrder pending = RechargeOrder.pending(orderId,
                bizNo == null ? "recharge:" + orderId : bizNo,
                userId, Money.ofCents(amountCents), CHANNEL, Instant.now());
        try {
            payments.insertRecharge(pending);
        } catch (DuplicateKeyException raced) {
            // 同一 requestId 并发首尾相接：回读已有订单继续收敛。
            RechargeOrder existing = payments.findRechargeByBizNo(pending.bizNo())
                    .orElseThrow(() -> new BizException(ErrorCode.PAYMENT_FAILED, "充值单并发登记冲突"));
            return resume(existing);
        }
        return complete(pending);
    }

    /** 幂等重放：已完成直接返回；PENDING 则补完支付+入账；FAILED 重新报支付失败。 */
    private Result resume(RechargeOrder order) {
        return switch (order.status()) {
            case SUCCEEDED -> toResult(order);
            case FAILED -> throw new BizException(ErrorCode.PAYMENT_FAILED,
                    "充值单已失败 orderId=" + order.id());
            case PENDING -> complete(order);
        };
    }

    private Result complete(RechargeOrder order) {
        PaymentGateway.ChargeResult charged = gateway.charge(
                new PaymentGateway.ChargeCommand(order.id(), order.userId(), order.amount(), CHANNEL));
        if (!charged.success()) {
            if (!payments.markRechargeFailed(order.id())) {
                log.warn("充值失败但订单已非 PENDING orderId={}", order.id());
            }
            throw new BizException(ErrorCode.PAYMENT_FAILED, charged.failureReason());
        }
        // 用户账户开通放在事务外（与结算用例一致），避免 ODKU 破坏账户加锁顺序。
        PaymentWallets.requireUser(wallets, order.userId());
        try {
            transaction.executeWithoutResult(status -> postRecharge(order, charged.channelTradeNo()));
        } catch (DuplicateKeyException raced) {
            // 同一 requestId 的并发请求同时通过幂等预检时，wallet_ledger 唯一索引只放行一腿；
            // 失败方回滚后按订单终态收敛，不能把幂等竞争暴露成渠道失败。
            log.info("充值入账并发冲突，按订单终态收敛 orderId={}", order.id());
        }
        RechargeOrder succeeded = payments.findRechargeById(order.id()).orElse(order);
        if (!succeeded.succeeded()) {
            throw new BizException(ErrorCode.PAYMENT_FAILED, "充值入账冲突且订单未成功 orderId=" + order.id());
        }
        return toResult(succeeded);
    }

    private void postRecharge(RechargeOrder order, String channelTradeNo) {
        String ledgerBizNo = "recharge:" + order.id();
        if (!wallets.ledgerExists(ledgerBizNo)) {
            WalletAccount platform = PaymentWallets.requirePlatform(wallets);
            WalletAccount user = wallets.findByOwner(order.userId(),
                            com.peergrab.core.model.wallet.AccountType.USER)
                    .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                            "USER 账户缺失 userId=" + order.userId()));
            WalletPosting.post(wallets, idGenerator, ledgerBizNo,
                    LedgerEntry.RefType.RECHARGE, order.id(),
                    List.of(WalletPosting.Leg.debit(platform.id(), order.userId(), order.amount()),
                            WalletPosting.Leg.credit(user.id(), order.userId(), order.amount())));
        }
        if (!payments.markRechargeSucceeded(order.id(), channelTradeNo)) {
            throw new IllegalStateException("充值单状态已变化 orderId=" + order.id());
        }
    }

    private static Result toResult(RechargeOrder order) {
        return new Result(order.id(), order.bizNo(), order.amount().cents(),
                order.status().name(), order.channelTradeNo());
    }
}
