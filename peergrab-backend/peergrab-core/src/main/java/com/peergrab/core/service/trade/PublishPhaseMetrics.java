package com.peergrab.core.service.trade;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Separate connection-holding transaction time from preparation and cache latency. */
@Component
public class PublishPhaseMetrics {

    public enum Stage {
        REQUEST("request"), VALIDATION("validation"), REPLAY_READ("replay_read"),
        QUOTE("quote"), DB_TRANSACTION("db_transaction"), POST_COMMIT("post_commit");

        private final String label;

        Stage(String label) {
            this.label = label;
        }
    }

    private final EnumMap<Stage, Timer> timers = new EnumMap<>(Stage.class);
    private final Counter transactionTimeouts;

    public PublishPhaseMetrics(MeterRegistry registry) {
        for (Stage stage : Stage.values()) {
            timers.put(stage, Timer.builder("peergrab.publish.phase")
                    .description("Publish stage duration; DB transaction includes commit and resource cleanup")
                    .tag("stage", stage.label)
                    .publishPercentileHistogram()
                    .register(registry));
        }
        transactionTimeouts = Counter.builder("peergrab.publish.transaction.timeouts")
                .description("Publish transactions rolled back after a transaction or JDBC query timeout")
                .register(registry);
    }

    public <T> T time(Stage stage, Supplier<T> action) {
        long start = System.nanoTime();
        try {
            return action.get();
        } finally {
            timers.get(stage).record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        }
    }

    public void time(Stage stage, Runnable action) {
        time(stage, () -> {
            action.run();
            return null;
        });
    }

    public void transactionTimedOut() {
        transactionTimeouts.increment();
    }
}
