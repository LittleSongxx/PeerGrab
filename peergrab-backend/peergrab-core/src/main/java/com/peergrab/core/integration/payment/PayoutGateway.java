package com.peergrab.core.integration.payment;

import com.peergrab.shared.Money;

/**
 * 出款渠道端口（提现方向）。
 *
 * <p>真实资金场景应"先落出款单、再异步打款、最后回写结果"；当前 Mock 实现同步成功，
 * 供 Phase 6 演示审核通过后的冻结资金出账。</p>
 */
public interface PayoutGateway {

    record PayoutCommand(long withdrawId, long userId, Money amount) {}

    record PayoutResult(boolean success, String channelTradeNo, String failureReason) {
        public static PayoutResult success(String channelTradeNo) {
            return new PayoutResult(true, channelTradeNo, null);
        }

        public static PayoutResult failure(String reason) {
            return new PayoutResult(false, null, reason);
        }
    }

    /**
     * Execute or retrieve the receipt by withdrawId. Resolve an uncertain result against that
     * same channel key before attempting delivery again. Return failure only for a definitive decline.
     */
    PayoutResult payout(PayoutCommand command);
}
