package com.peergrab.worker;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Probe every enabled lane; a healthy deadline lane cannot conceal stalled payments or MQ delivery. */
@Component("workerScheduler")
public class WorkerSchedulerHealthIndicator implements HealthIndicator {

    private final Map<String, Probe> probes = new LinkedHashMap<>();

    public WorkerSchedulerHealthIndicator(Map<String, ThreadPoolTaskScheduler> schedulers,
                                          Environment environment, MeterRegistry metrics) {
        boolean critical = role(environment, "critical"), delivery = role(environment, "delivery");
        boolean maintenance = role(environment, "maintenance");
        Map<String, Boolean> enabled = Map.of(
                "fastTaskScheduler", critical, "paymentScheduler", critical,
                "mqSendScheduler", delivery, "mqConsumerScheduler", critical || delivery,
                "maintenanceTaskScheduler", maintenance, "observabilityScheduler", true);
        enabled.forEach((name, active) -> {
            if (!active) return;
            ThreadPoolTaskScheduler scheduler = schedulers.get(name);
            if (scheduler == null) throw new IllegalStateException("Missing worker scheduler " + name);
            long limit = environment.getProperty("peergrab.worker.health." + name + "-max-age-seconds",
                    Long.class, name.equals("maintenanceTaskScheduler") ? 300L : 30L);
            if (limit < 1) throw new IllegalArgumentException("Scheduler health age must be positive");
            Probe probe = new Probe(limit, System::nanoTime);
            probes.put(name, probe);
            scheduler.scheduleWithFixedDelay(probe::tick, Instant.now().plusSeconds(5), Duration.ofSeconds(5));
            Gauge.builder("peergrab.worker.scheduler.heartbeat.age.seconds", probe, Probe::ageSeconds)
                    .tag("scheduler", name).register(metrics);
            Gauge.builder("peergrab.worker.scheduler.active", scheduler, ThreadPoolTaskScheduler::getActiveCount)
                    .tag("scheduler", name).register(metrics);
        });
    }

    private static boolean role(Environment environment, String role) {
        return environment.getProperty("peergrab.worker.roles." + role, Boolean.class, true);
    }

    @Override public Health health() {
        boolean healthy = probes.values().stream().allMatch(Probe::healthy);
        Map<String, Double> ages = new LinkedHashMap<>();
        probes.forEach((name, probe) -> ages.put(name, probe.ageSeconds()));
        return (healthy ? Health.up() : Health.down()).withDetail("schedulerAgeSeconds", ages).build();
    }

    static final class Probe {
        private final AtomicLong tick;
        private final long limit;
        private final LongSupplier clock;
        Probe(long limitSeconds, LongSupplier clock) {
            this.clock = clock; this.limit = limitSeconds;
            this.tick = new AtomicLong(clock.getAsLong());
        }
        void tick() { tick.set(clock.getAsLong()); }
        double ageSeconds() { return Math.max(0, clock.getAsLong() - tick.get()) / 1_000_000_000.0; }
        boolean healthy() { return ageSeconds() <= limit; }
    }
}
