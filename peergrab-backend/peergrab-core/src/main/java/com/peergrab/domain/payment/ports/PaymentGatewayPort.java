package com.peergrab.domain.payment.ports;

import com.peergrab.shared.Money;

/**
 * 支付渠道端口（充值方向）。
 *
 * <p>本阶段只有 Mock 实现：同步返回成功并给出渠道流水号。
 * 真实接入时应改为异步回调 + 幂等处理，端口语义保持不变。</p>
 */
public interface PaymentGatewayPort {

    record ChargeCommand(long orderId, long userId, Money amount, String channel) {}

    record ChargeResult(boolean success, String channelTradeNo, String failureReason) {
        public static ChargeResult success(String channelTradeNo) {
            return new ChargeResult(true, channelTradeNo, null);
        }

        public static ChargeResult failure(String reason) {
            return new ChargeResult(false, null, reason);
        }
    }

    ChargeResult charge(ChargeCommand command);
}
