package com.peergrab.worker;

import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import net.javacrumbs.shedlock.support.KeepAliveLockProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/** Database-clock leases coordinate maintenance even while Redis/MQ is unavailable. */
@Configuration(proxyBeanMethods = false)
@EnableSchedulerLock(defaultLockAtMostFor = "PT10M")
public class WorkerLockConfig {
    @Bean(destroyMethod = "shutdown")
    public ScheduledExecutorService workerLockRenewal() {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "peergrab-job-lease");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Bean
    public LockProvider workerLockProvider(JdbcTemplate jdbc, ScheduledExecutorService workerLockRenewal) {
        var delegate = new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(jdbc).withTableName("worker_job_lock").usingDbTime().build());
        return new KeepAliveLockProvider(delegate, workerLockRenewal);
    }
}
