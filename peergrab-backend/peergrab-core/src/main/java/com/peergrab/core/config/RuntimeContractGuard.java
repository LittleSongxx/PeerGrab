package com.peergrab.core.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import java.time.Duration;
import java.util.UUID;

/** Reject drift in effective runtime settings, including environment/CLI overrides. */
@Component("runtimeContract")
@DependsOnDatabaseInitialization
@ConditionalOnProperty(name = "peergrab.runtime-contract.enabled", havingValue = "true", matchIfMissing = true)
public class RuntimeContractGuard implements SmartLifecycle, HealthIndicator {
    private static final Logger log = LoggerFactory.getLogger(RuntimeContractGuard.class);
    private final String id = UUID.randomUUID().toString();
    private final String process;
    private final String fingerprint;
    private final RuntimeContractRegistry registry;
    private final ConfigurableApplicationContext context;
    private volatile boolean running;
    private volatile boolean healthy;
    private volatile long lastSuccess;

    public RuntimeContractGuard(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                Environment environment, ConfigurableApplicationContext context) {
        this.registry = new RuntimeContractRegistry(jdbc, manager);
        this.process = environment.getProperty("spring.application.name", "peergrab");
        this.fingerprint = BusinessContract.fingerprint(environment);
        this.context = context;
    }

    @Override public int getPhase() { return Integer.MIN_VALUE + 100; }
    @Override public boolean isRunning() { return running; }
    @Override public void start() {
        registry.register(id, process, fingerprint);
        lastSuccess = System.nanoTime();
        healthy = running = true;
    }

    @Scheduled(fixedDelay = 10000, scheduler = "runtimeContractScheduler")
    public void renew() {
        if (!running) return;
        try {
            registry.register(id, process, fingerprint);
            lastSuccess = System.nanoTime();
            healthy = true;
        } catch (RuntimeException failure) {
            healthy = false;
            log.error("Runtime business-contract renewal failed", failure);
            // Stop before the database lease can expire and another contract can take over.
            if (failure instanceof IllegalStateException
                    || System.nanoTime() - lastSuccess > Duration.ofSeconds(60).toNanos()) {
                Thread shutdown = new Thread(context::close, "runtime-contract-stop");
                shutdown.setDaemon(true);
                shutdown.start();
            }
        }
    }

    @Override public void stop() {
        running = healthy = false;
        try { registry.unregister(id); }
        catch (RuntimeException failure) { log.warn("Contract lease will expire after shutdown", failure); }
    }

    @Override public Health health() {
        return (running && healthy ? Health.up() : Health.down())
                .withDetail("contract", fingerprint).build();
    }
}
