package com.peergrab.presentation.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 登录失败限速（IP + 身份维度）。
 *
 * <p>P13 起主实现走 Redis Lua：一次原子脚本完成“窗口计数 + 达阈值上锁”，
 * 多 API 实例共享同一份失败计数，公开站点上的暴力尝试不再按实例数放大。
 * Redis 不可用时自动降级为进程内固定窗口（语义不变，只退化为每实例限速）。</p>
 *
 * <p>阈值来自 peergrab.auth.login.*：窗口内失败达到 max-attempts 后锁定 lock-seconds；
 * 成功登录清除计数。</p>
 */
@Component
public class LoginAttemptGuard {

    private static final Logger log = LoggerFactory.getLogger(LoginAttemptGuard.class);

    private static final String FAIL_KEY_PREFIX = "peergrab:login:{";
    private static final String FAIL_KEY_SUFFIX = "}:fail";
    private static final String LOCK_KEY_SUFFIX = "}:lock";

    /** INCR 窗口计数；首次设置窗口过期；达到阈值时写锁定 key。 */
    private static final DefaultRedisScript<Long> FAIL_SCRIPT = new DefaultRedisScript<>(
            """
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
                redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[1]))
            end
            if count >= tonumber(ARGV[2]) then
                redis.call('SET', KEYS[2], '1', 'PX', tonumber(ARGV[3]))
            end
            return count
            """,
            Long.class);

    private final boolean enabled;
    private final int maxAttempts;
    private final long windowMillis;
    private final long lockMillis;
    private final LongSupplier clock;
    private final StringRedisTemplate redis;
    private final ConcurrentHashMap<String, Attempts> attempts = new ConcurrentHashMap<>();
    private final AtomicLong lastPruneMillis = new AtomicLong();

    @Autowired
    public LoginAttemptGuard(@Value("${peergrab.auth.login.enabled:true}") boolean enabled,
                             @Value("${peergrab.auth.login.max-attempts:5}") int maxAttempts,
                             @Value("${peergrab.auth.login.window-seconds:60}") int windowSeconds,
                             @Value("${peergrab.auth.login.lock-seconds:300}") int lockSeconds,
                             StringRedisTemplate redis) {
        this(enabled, maxAttempts, windowSeconds, lockSeconds, System::currentTimeMillis, redis);
    }

    /** 纯本地实现（单测/无 Redis 环境）。 */
    public LoginAttemptGuard(boolean enabled, int maxAttempts, int windowSeconds, int lockSeconds) {
        this(enabled, maxAttempts, windowSeconds, lockSeconds, System::currentTimeMillis, null);
    }

    /** 测试用时钟注入构造（纯本地实现）。 */
    LoginAttemptGuard(boolean enabled, int maxAttempts, int windowSeconds, int lockSeconds,
                      LongSupplier clock) {
        this(enabled, maxAttempts, windowSeconds, lockSeconds, clock, null);
    }

    private LoginAttemptGuard(boolean enabled, int maxAttempts, int windowSeconds, int lockSeconds,
                              LongSupplier clock, StringRedisTemplate redis) {
        this.enabled = enabled;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.windowMillis = Math.max(1, windowSeconds) * 1000L;
        this.lockMillis = Math.max(1, lockSeconds) * 1000L;
        this.clock = clock;
        this.redis = redis;
    }

    /** 是否允许本次登录尝试（只读，不增加失败计数）。 */
    public boolean allow(String key) {
        if (!enabled) {
            return true;
        }
        if (redis != null) {
            try {
                Boolean locked = redis.hasKey(lockKey(key));
                return !Boolean.TRUE.equals(locked);
            } catch (RuntimeException e) {
                log.debug("登录限速 Redis 不可用，降级为进程内窗口 key={}", key, e);
            }
        }
        return allowLocally(key);
    }

    public void recordFailure(String key) {
        if (!enabled) {
            return;
        }
        if (redis != null) {
            try {
                redis.execute(FAIL_SCRIPT,
                        List.of(failKey(key), lockKey(key)),
                        String.valueOf(windowMillis),
                        String.valueOf(maxAttempts),
                        String.valueOf(lockMillis));
                return;
            } catch (RuntimeException e) {
                log.debug("登录失败计数写 Redis 失败，降级为进程内窗口 key={}", key, e);
            }
        }
        recordFailureLocally(key);
    }

    public void recordSuccess(String key) {
        if (!enabled) {
            return;
        }
        if (redis != null) {
            try {
                redis.delete(List.of(failKey(key), lockKey(key)));
            } catch (RuntimeException e) {
                log.debug("清除登录失败计数失败 key={}", key, e);
            }
        }
        attempts.remove(key);
    }

    private boolean allowLocally(String key) {
        long now = clock.getAsLong();
        pruneStale(now);
        Attempts current = attempts.compute(key, (ignored, existing) -> {
            if (existing == null) return new Attempts(now);
            if (existing.lockedUntil > now) return existing;
            if (now - existing.windowStart >= windowMillis) return new Attempts(now);
            return existing;
        });
        return current.lockedUntil <= now;
    }

    private void recordFailureLocally(String key) {
        long now = clock.getAsLong();
        attempts.compute(key, (ignored, existing) -> {
            Attempts bucket = existing == null || now - existing.windowStart >= windowMillis
                    ? new Attempts(now) : existing;
            bucket.failures++;
            if (bucket.failures >= maxAttempts) {
                bucket.lockedUntil = now + lockMillis;
            }
            return bucket;
        });
    }

    /** 定期清理"窗口已过且未锁定"的 key，避免大量一次性来源把内存撑大。 */
    private void pruneStale(long now) {
        long last = lastPruneMillis.get();
        if (now - last < 60_000L) return;
        if (!lastPruneMillis.compareAndSet(last, now)) return;
        attempts.entrySet().removeIf(entry -> {
            Attempts attemptsForIp = entry.getValue();
            return attemptsForIp.lockedUntil <= now && now - attemptsForIp.windowStart >= windowMillis;
        });
    }

    /** 测试/指标用：当前跟踪的 key 数量。 */
    int trackedKeys() {
        return attempts.size();
    }

    private static String failKey(String key) {
        return FAIL_KEY_PREFIX + hash(key) + FAIL_KEY_SUFFIX;
    }

    private static String lockKey(String key) {
        return FAIL_KEY_PREFIX + hash(key) + LOCK_KEY_SUFFIX;
    }

    private static String hash(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(String.valueOf(key).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /**
     * 限速维度用的客户端 IP。
     *
     * <p>只有当连接直接来自可信代理（本机/容器私网，即 nginx/负载均衡）时才解析
     * X-Forwarded-For，并从右往左取第一个非可信 IP——代理只会<b>追加</b>真实来源，
     * 最右侧的可信段才是代理自己，再往左第一个不可信段就是真实客户端。
     * 直接访问本进程的公网客户端一律使用 remoteAddr，避免伪造头绕过登录限速。</p>
     */
    public static String clientIp(jakarta.servlet.http.HttpServletRequest request) {
        if (request == null) return "unknown";
        String remote = request.getRemoteAddr();
        if (remote == null || remote.isBlank()) return "unknown";
        if (!isTrustedProxy(remote)) return remote;
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded == null || forwarded.isBlank()) return remote;
        String[] hops = forwarded.split(",");
        for (int index = hops.length - 1; index >= 0; index--) {
            String hop = hops[index].trim();
            if (!hop.isEmpty() && !isTrustedProxy(hop)) return hop;
        }
        return remote;
    }

    /** 代理链中可直接信任的本机/私网地址段（Docker 网桥、loopback）。 */
    static boolean isTrustedProxy(String address) {
        if (address == null) return false;
        String host = address.startsWith("[") && address.contains("]")
                ? address.substring(0, address.indexOf(']') + 1) : address;
        if (host.startsWith("127.") || "::1".equals(host) || "[::1]".equals(host)) return true;
        if (host.startsWith("10.") || host.startsWith("192.168.")) return true;
        if (host.startsWith("172.")) {
            String[] parts = host.split("\\.");
            if (parts.length > 1) {
                try {
                    int second = Integer.parseInt(parts[1]);
                    return second >= 16 && second <= 31;
                } catch (NumberFormatException ignored) {
                    return false;
                }
            }
        }
        return false;
    }

    private static final class Attempts {
        private final long windowStart;
        private int failures;
        private long lockedUntil;

        private Attempts(long windowStart) {
            this.windowStart = windowStart;
        }
    }
}
