package com.peergrab.core.integration.payment;

import com.peergrab.core.integration.payment.PaymentGateway;
import com.peergrab.core.integration.payment.PayoutGateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Mock 支付/出款渠道：同步返回成功。
 *
 * <p>这是 Phase 6 的唯一渠道实现，用于跑通"充值入账 / 提现审核出账"的账务链路；
 * 真实接入（支付宝/微信/银行存管）需要改为异步回调 + 回执幂等，端口不变。
 * 关闭 mock（{@code peergrab.payment.mock-enabled=false}）时本 Bean 不装配，
 * 依赖支付渠道的用例会启动失败——这是刻意的 fail-fast，避免线上误用 Mock 渠道。</p>
 */
@Component
@ConditionalOnProperty(name = "peergrab.payment.mock-enabled", havingValue = "true", matchIfMissing = true)
public class MockPaymentGatewayAdapter implements PaymentGateway, PayoutGateway {

    private static final Logger log = LoggerFactory.getLogger(MockPaymentGatewayAdapter.class);

    private final AtomicLong sequence = new AtomicLong();

    @Override
    public ChargeResult charge(ChargeCommand command) {
        String tradeNo = "MOCK-PAY-" + command.orderId() + "-" + sequence.incrementAndGet();
        log.info("Mock 充值支付成功 orderId={} userId={} amountCents={} tradeNo={}",
                command.orderId(), command.userId(), command.amount().cents(), tradeNo);
        return ChargeResult.success(tradeNo);
    }

    @Override
    public PayoutResult payout(PayoutCommand command) {
        String tradeNo = "MOCK-OUT-" + command.withdrawId() + "-" + sequence.incrementAndGet();
        log.info("Mock 提现出款成功 withdrawId={} userId={} amountCents={} tradeNo={}",
                command.withdrawId(), command.userId(), command.amount().cents(), tradeNo);
        return PayoutResult.success(tradeNo);
    }
}
