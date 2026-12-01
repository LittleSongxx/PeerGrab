package com.peergrab.worker;

import com.peergrab.core.repository.payment.PaymentRepository;
import com.peergrab.core.repository.payment.PaymentRepository.Work;
import com.peergrab.core.service.trade.ApproveWithdrawService;
import com.peergrab.core.service.trade.RechargeService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;

/** Process durable payment orders independently of MQ and request threads. */
@Component
@WorkerRole("critical")
public class PaymentRecoveryJob {
    private static final Logger log = LoggerFactory.getLogger(PaymentRecoveryJob.class);
    private final PaymentRepository payments;
    private final RechargeService recharge;
    private final ApproveWithdrawService payout;

    public PaymentRecoveryJob(PaymentRepository payments, RechargeService recharge, ApproveWithdrawService payout) {
        this.payments = payments;
        this.recharge = recharge;
        this.payout = payout;
    }

    @Scheduled(fixedDelayString = "${peergrab.payment.recovery-ms:2000}", scheduler = "paymentScheduler")
    public void recover() {
        process(Work.PAYOUT, payout::recover);
        process(Work.RECHARGE, recharge::recover);
    }

    private void process(Work work, LongConsumer handler) {
        long started = System.nanoTime();
        List<Long> due;
        try {
            due = payments.findDue(work, 20);
        } catch (RuntimeException failure) {
            log.warn("扫描待恢复支付订单失败 kind={}", work, failure);
            return;
        }
        for (long id : due) {
            if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(5)) break;
            try {
                handler.accept(id);
            } catch (RuntimeException failure) {
                log.warn("读取待恢复支付订单失败 kind={} id={}", work, id, failure);
            }
        }
    }
}
