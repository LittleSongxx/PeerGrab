package com.peergrab.core.integration.ratelimit;

import com.peergrab.core.integration.ratelimit.GrabRateLimiter;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * P7 本地热点限流实现。
 *
 * 口径是"单实例、按 errandId、每秒最多 N 个抢单请求"。正常情况下由
 * RedisGrabRateLimiterAdapter 做跨实例共享限流；本类只作为 Redis 故障时的本机降级实现。
 */
@Component
public class LocalGrabRateLimiterAdapter implements GrabRateLimiter {

    private final boolean enabled;
    private final int permitsPerSecond;
    private final Map<Long, WindowCounter> counters = new ConcurrentHashMap<>();
    private final AtomicLong lastPruneSecond = new AtomicLong();

    public LocalGrabRateLimiterAdapter(
            @Value("${peergrab.grab.limit.enabled:true}") boolean enabled,
            @Value("${peergrab.grab.limit.rate:500}") int permitsPerSecond) {
        this.enabled = enabled;
        this.permitsPerSecond = Math.max(1, permitsPerSecond);
    }

    @Override
    public boolean tryPass(long errandId, long runnerId) {
        if (!enabled) {
            return true;
        }
        long currentSecond = System.currentTimeMillis() / 1000;
        WindowCounter counter = counters.compute(errandId, (id, old) -> {
            if (old == null || old.second != currentSecond) {
                return new WindowCounter(currentSecond);
            }
            return old;
        });
        boolean passed = counter.count.incrementAndGet() <= permitsPerSecond;
        // 按时间触发清理：原来的 second%64==0 只有请求恰好落在那一秒才会清理，
        // 长期运行会让 counters 只增不减。
        long lastPrune = lastPruneSecond.get();
        if (currentSecond - lastPrune >= 60 && lastPruneSecond.compareAndSet(lastPrune, currentSecond)) {
            prune(currentSecond);
        }
        return passed;
    }

    private void prune(long currentSecond) {
        Iterator<Map.Entry<Long, WindowCounter>> iterator = counters.entrySet().iterator();
        while (iterator.hasNext()) {
            if (currentSecond - iterator.next().getValue().second > 60) {
                iterator.remove();
            }
        }
    }

    private static final class WindowCounter {
        private final long second;
        private final AtomicInteger count = new AtomicInteger();

        private WindowCounter(long second) {
            this.second = second;
        }
    }
}
