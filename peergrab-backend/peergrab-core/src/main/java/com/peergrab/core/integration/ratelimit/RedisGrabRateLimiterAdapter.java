package com.peergrab.core.integration.ratelimit;

import com.peergrab.core.integration.ratelimit.GrabRateLimiter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 跨实例的单任务热点限流（Redis Lua 令牌桶）。
 *
 * <p>为什么不用单机 Sentinel：抢单请求会被负载均衡打到任意 API 副本，单机阈值 × N
 * 等于全局限额被副本数放大；真正的全局热点预算必须放在共享存储里。这里用 Redis
 * 令牌桶，键按 errandId 隔离，一个爆款任务不会误伤其他任务。</p>
 *
 * <p>Redis 不可用时降级到本机固定窗口：限流精度下降，但抢单入口不因治理组件故障而整体
 * 不可用；正确性仍由后面的 Lua 名额预占 + DB CAS 兜底。</p>
 */
@Primary
@Component
public class RedisGrabRateLimiterAdapter implements GrabRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisGrabRateLimiterAdapter.class);
    private static final String KEY_PREFIX = "peergrab:rl:v1:errand:";
    private static final DefaultRedisScript<List> SCRIPT = new DefaultRedisScript<>();

    static {
        SCRIPT.setLocation(new ClassPathResource("lua/errand-rate-limit.lua"));
        SCRIPT.setResultType(List.class);
    }

    private final StringRedisTemplate redis;
    private final LocalGrabRateLimiterAdapter localFallback;
    private final boolean enabled;
    private final double permitsPerSecond;
    private final int burst;

    public RedisGrabRateLimiterAdapter(
            StringRedisTemplate redis,
            LocalGrabRateLimiterAdapter localFallback,
            @Value("${peergrab.grab.limit.enabled:true}") boolean enabled,
            @Value("${peergrab.grab.limit.rate:500}") double permitsPerSecond,
            @Value("${peergrab.grab.limit.burst:1000}") int burst) {
        if (!Double.isFinite(permitsPerSecond) || permitsPerSecond <= 0 || burst < 1) {
            throw new IllegalArgumentException("抢单热点限流速率与桶容量必须为有效正数");
        }
        this.redis = redis;
        this.localFallback = localFallback;
        this.enabled = enabled;
        this.permitsPerSecond = permitsPerSecond;
        this.burst = burst;
    }

    @Override
    public boolean tryPass(long errandId, long runnerId) {
        if (!enabled) {
            return true;
        }
        if (errandId <= 0) {
            return localFallback.tryPass(errandId, runnerId);
        }
        try {
            List<?> result = redis.execute(SCRIPT, List.of(KEY_PREFIX + errandId),
                    String.valueOf(permitsPerSecond), String.valueOf(burst));
            if (result == null || result.size() < 2) {
                return localFallback.tryPass(errandId, runnerId);
            }
            return ((Number) result.get(0)).longValue() == 1L;
        } catch (RuntimeException e) {
            log.warn("抢单共享限流不可用，降级到本机固定窗口：{}", e.getClass().getSimpleName());
            return localFallback.tryPass(errandId, runnerId);
        }
    }
}
