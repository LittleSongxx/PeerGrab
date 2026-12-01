package com.peergrab.worker;

import io.micrometer.core.instrument.MeterRegistry;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Invocation metrics are distinct from business success; backlog age supplies the latter signal. */
@Aspect
@Component
public class WorkerTaskMetrics {
    private final MeterRegistry registry;
    private final ConcurrentHashMap<String, AtomicLong> starts = new ConcurrentHashMap<>();
    public WorkerTaskMetrics(MeterRegistry registry) { this.registry = registry; }

    @Around("execution(public * com.peergrab.worker..*(..)) && @annotation(org.springframework.scheduling.annotation.Scheduled)")
    public Object measure(ProceedingJoinPoint call) throws Throwable {
        String task = call.getSignature().getDeclaringType().getSimpleName() + "." + call.getSignature().getName();
        AtomicLong started = starts.computeIfAbsent(task, key -> {
            AtomicLong value = new AtomicLong();
            io.micrometer.core.instrument.Gauge.builder("peergrab.worker.task.running.seconds", value,
                    v -> v.get() == 0 ? 0 : (System.nanoTime() - v.get()) / 1_000_000_000.0)
                    .tag("task", key).register(registry);
            return value;
        });
        long before = System.nanoTime();
        started.set(before);
        try { return call.proceed(); }
        catch (Throwable failure) {
            registry.counter("peergrab.worker.task.failures", "task", task).increment();
            throw failure;
        } finally {
            started.set(0);
            registry.timer("peergrab.worker.task.invocation", "task", task)
                    .record(System.nanoTime() - before, java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }
}
