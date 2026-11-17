package com.peergrab.domain.payment.model;

import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;

import java.time.Instant;

/**
 * 充值单（Mock 渠道同步返回）。
 *
 * <p>生命周期只有 PENDING -> SUCCEEDED / FAILED，金额不可修改。
 * 账本幂等由 {@code wallet_ledger.biz_no = "recharge:" + id} 的唯一索引保证；
 * 客户端重试幂等由 {@code biz_no} 的唯一索引保证。</p>
 */
public record RechargeOrder(long id, String bizNo, long userId, Money amount,
                            Status status, String channel, String channelTradeNo,
                            Instant createdAt, Instant paidAt) {

    public enum Status { PENDING, SUCCEEDED, FAILED }

    public RechargeOrder {
        if (amount == null || amount.cents() <= 0) {
            throw new IllegalArgumentException("充值金额必须为正");
        }
    }

    public static RechargeOrder pending(long id, String bizNo, long userId, Money amount,
                                        String channel, Instant createdAt) {
        return new RechargeOrder(id, bizNo, userId, amount, Status.PENDING, channel, null, createdAt, null);
    }

    /** 同步支付成功；重复推进同一订单属于状态冲突而不是幂等成功。 */
    public RechargeOrder succeed(String channelTradeNo, Instant paidAt) {
        requirePending();
        return new RechargeOrder(id, bizNo, userId, amount, Status.SUCCEEDED,
                channel, channelTradeNo, createdAt, paidAt);
    }

    public RechargeOrder fail() {
        requirePending();
        return new RechargeOrder(id, bizNo, userId, amount, Status.FAILED,
                channel, channelTradeNo, createdAt, paidAt);
    }

    public boolean succeeded() {
        return status == Status.SUCCEEDED;
    }

    private void requirePending() {
        if (status != Status.PENDING) {
            throw new BizException(ErrorCode.PAYMENT_FAILED, "充值单不是待支付状态: " + status);
        }
    }
}
