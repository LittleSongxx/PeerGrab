package com.peergrab.worker;

import com.peergrab.core.service.trade.CreditCalibrationService;
import com.peergrab.core.model.credit.CreditEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 信用分快照每日校准。
 *
 * 业务写入和每日校准使用同一事件回放规则；校准移除 30 天窗口外事件影响。
 */
@Component
@WorkerRole("maintenance")
public class CreditCalibrationJob {

    private static final Logger log = LoggerFactory.getLogger(CreditCalibrationJob.class);

    private final CreditCalibrationService service;
    private final int batchSize;

    public CreditCalibrationJob(CreditCalibrationService service,
                                @Value("${peergrab.credit.calibration-batch-size:1000}") int batchSize) {
        this.service = service;
        this.batchSize = batchSize;
    }

    @Scheduled(cron = "${peergrab.credit.calibration-cron:0 0 3 * * ?}", scheduler = "maintenanceTaskScheduler")
    @net.javacrumbs.shedlock.spring.annotation.SchedulerLock(name="credit-calibration", lockAtMostFor="PT10M", lockAtLeastFor="PT1M")
    public void calibrate() {
        int total = 0;
        int changed;
        int batches = 0;
        do {
            changed = service.calibrate(CreditEventType.WINDOW_DAYS, batchSize);
            total += changed;
            batches++;
        } while (changed == batchSize && batches < 1000);
        if (batches == 1000 && changed == batchSize) {
            log.warn("信用分快照校准达到单轮批次上限，剩余数据留待下一轮");
        }
        if (total > 0) log.info("信用分快照校准完成 changed={} batches={}", total, batches);
    }
}
