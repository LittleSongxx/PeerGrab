package com.peergrab.core.integration.auth;

import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * WebSocket 一次性握手票据。
 *
 * <p>浏览器原生 WebSocket 不能带自定义 Authorization 头，但也不应把长期 access
 * token 放进 URL。前端先用 Bearer access 换取 30 秒、单次使用的 ticket，握手时
 * 由本服务原子消费；ticket 不落日志，不随 URL 长期暴露。票据值同时携带 userId
 * 与 access token，握手后仍走原有 session 复核逻辑。</p>
 */
@Service
public class WsTicketService {

    private static final String KEY_PREFIX = "peergrab:ws:ticket:";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DefaultRedisScript<String> CONSUME_SCRIPT = new DefaultRedisScript<>(
            "local v = redis.call('GET', KEYS[1]); if v then redis.call('DEL', KEYS[1]); return v end; return nil",
            String.class);

    private final StringRedisTemplate redis;
    private final Duration ttl;

    public WsTicketService(StringRedisTemplate redis,
                           @Value("${peergrab.auth.ws-ticket.ttl-seconds:30}") long ttlSeconds) {
        this.redis = redis;
        this.ttl = Duration.ofSeconds(Math.max(5, ttlSeconds));
    }

    public record Ticket(long userId, String accessToken) {}

    public long ttlSeconds() {
        return ttl.toSeconds();
    }

    public String issue(long userId, String accessToken) {
        if (accessToken == null || accessToken.isBlank()) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "缺少 access token");
        }
        String ticket = randomTicket();
        try {
            redis.opsForValue().set(key(ticket), userId + ":" + accessToken, ttl);
        } catch (RuntimeException e) {
            throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE, "WebSocket ticket 依赖 Redis 不可用");
        }
        return ticket;
    }

    public Optional<Ticket> consume(String ticket) {
        if (ticket == null || ticket.isBlank()) return Optional.empty();
        try {
            String value = redis.execute(CONSUME_SCRIPT, List.of(key(ticket)));
            if (value == null || value.isBlank()) return Optional.empty();
            int separator = value.indexOf(':');
            if (separator <= 0 || separator == value.length() - 1) return Optional.empty();
            long userId = Long.parseLong(value.substring(0, separator));
            String accessToken = value.substring(separator + 1);
            return Optional.of(new Ticket(userId, accessToken));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static String randomTicket() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String key(String ticket) {
        return KEY_PREFIX + sha256(ticket);
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) out.append(String.format("%02x", b));
            return out.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
