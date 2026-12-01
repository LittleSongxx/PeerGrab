package com.peergrab.core.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "peergrab.runtime-contract.enabled", havingValue = "true", matchIfMissing = true)
public class RuntimeContractSchedulerConfig {
    @Bean
    public ThreadPoolTaskScheduler runtimeContractScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("runtime-contract-");
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
}
