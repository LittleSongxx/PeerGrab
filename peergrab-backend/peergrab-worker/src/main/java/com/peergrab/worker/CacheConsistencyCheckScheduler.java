package com.peergrab.worker;

import com.peergrab.core.service.query.CacheConsistencyCheckService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 一致性校验的调度壳：业务逻辑在 application 层（可被集成测试直接注入），
 * worker 只负责"每 5 分钟触发一次"。
 */
@Component
@WorkerRole("maintenance")
public class CacheConsistencyCheckScheduler {

    private final CacheConsistencyCheckService checkService;

    public CacheConsistencyCheckScheduler(CacheConsistencyCheckService checkService) {
        this.checkService = checkService;
    }

    @Scheduled(fixedDelayString = "${peergrab.cache.check-interval-ms:300000}", scheduler = "maintenanceTaskScheduler")
    @net.javacrumbs.shedlock.spring.annotation.SchedulerLock(name="cache-check", lockAtMostFor="PT10M", lockAtLeastFor="PT1M")
    public void check() {
        checkService.runOnce();
    }
}
