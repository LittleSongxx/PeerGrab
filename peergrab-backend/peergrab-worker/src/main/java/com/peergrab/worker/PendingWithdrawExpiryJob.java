package com.peergrab.worker;

import com.peergrab.core.service.trade.ExpirePendingWithdrawService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 超时未审核提现申请的清理 job：超过 {@code peergrab.retention.pending-withdraw-days}
 * 仍 PENDING 的申请自动取消并解冻，避免用户余额长期卡在 frozen。
 *
 * <p>业务逻辑在应用层 {@link ExpirePendingWithdrawService}（可单测），worker 只做调度。</p>
 */
@Component
@WorkerRole("maintenance")
public class PendingWithdrawExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(PendingWithdrawExpiryJob.class);

    private final ExpirePendingWithdrawService service;
    private final boolean enabled;
    private final int pendingDays;
    private final int batchSize;

    @Autowired
    public PendingWithdrawExpiryJob(ExpirePendingWithdrawService service,
                                    @Value("${peergrab.retention.enabled:true}") boolean enabled,
                                    @Value("${peergrab.retention.pending-withdraw-days:7}") int pendingDays,
                                    @Value("${peergrab.retention.batch-size:500}") int batchSize) {
        this.service = service;
        this.enabled = enabled;
        this.pendingDays = Math.max(1, pendingDays);
        this.batchSize = Math.max(1, batchSize);
    }

    @Scheduled(cron = "${peergrab.retention.pending-withdraw-cron:0 30 6 * * ?}",
            scheduler = "maintenanceTaskScheduler")
    @net.javacrumbs.shedlock.spring.annotation.SchedulerLock(name="withdraw-expiry", lockAtMostFor="PT10M", lockAtLeastFor="PT1M")
    public void run() {
        expire();
    }

    /** 可被测试直接调用；返回本轮取消的申请数。 */
    public int expire() {
        if (!enabled) {
            return 0;
        }
        int expired;
        try {
            expired = service.expireOlderThan(pendingDays, batchSize);
        } catch (RuntimeException e) {
            log.warn("超时提现清理失败，下一轮重试 days={}", pendingDays, e);
            return 0;
        }
        if (expired > 0) {
            log.info("超时提现清理完成 expired={} days={}", expired, pendingDays);
        }
        return expired;
    }
}
