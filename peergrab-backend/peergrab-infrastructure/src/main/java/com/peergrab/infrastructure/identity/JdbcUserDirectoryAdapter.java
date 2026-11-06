package com.peergrab.infrastructure.identity;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.peergrab.domain.identity.model.Role;
import com.peergrab.domain.identity.model.UserProfile;
import com.peergrab.domain.identity.ports.UserDirectoryPort;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 用户目录的 JDBC 实现。
 *
 * <p>每请求都要解析“状态 + 角色”，所以按 peergrab.auth.actor-cache-ms 做短 TTL
 * 的 Caffeine 本地缓存（0 表示关闭）。缓存只缓存正结果/空结果最多 1 秒，
 * 禁用、“改角色”最坏延迟等于该 TTL，换取鉴权路径不查库。</p>
 */
@Repository
public class JdbcUserDirectoryAdapter implements UserDirectoryPort {

    private static final RowMapper<UserProfile> MAPPER = (rs, rowNum) -> new UserProfile(
            rs.getLong("id"),
            rs.getString("username"),
            rs.getString("nickname"),
            rs.getLong("campus_id"),
            UserProfile.Status.fromWire(rs.getString("status")),
            rs.getBigDecimal("rating_avg"),
            rs.getInt("rating_count"),
            rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;
    private final SnowflakeIdGenerator ids;
    private final Cache<Long, Optional<UserProfile>> profileCache;
    private final Cache<Long, Set<Role>> roleCache;

    public JdbcUserDirectoryAdapter(JdbcTemplate jdbc,
                                    SnowflakeIdGenerator ids,
                                    @Value("${peergrab.auth.actor-cache-ms:1000}") long actorCacheMillis) {
        this.jdbc = jdbc;
        this.ids = ids;
        long ttl = Math.max(0, actorCacheMillis);
        if (ttl == 0) {
            this.profileCache = null;
            this.roleCache = null;
        } else {
            Duration duration = Duration.ofMillis(ttl);
            this.profileCache = Caffeine.newBuilder()
                    .maximumSize(10_000)
                    .expireAfterWrite(duration)
                    .build();
            this.roleCache = Caffeine.newBuilder()
                    .maximumSize(10_000)
                    .expireAfterWrite(duration)
                    .build();
        }
    }

    @Override
    public Optional<UserProfile> findById(long userId) {
        if (profileCache == null) {
            return loadProfile(userId);
        }
        return profileCache.get(userId, this::loadProfile);
    }

    @Override
    public Optional<UserProfile> findByUsername(String username) {
        if (username == null || username.isBlank()) {
            return Optional.empty();
        }
        List<UserProfile> rows = jdbc.query("""
                SELECT id, username, nickname, campus_id, status, rating_avg, rating_count, created_at
                  FROM app_user WHERE username = ?
                """, MAPPER, username.trim());
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public boolean exists(long userId) {
        return findById(userId).isPresent();
    }

    @Override
    public Set<Role> rolesOf(long userId) {
        if (roleCache == null) {
            return loadRoles(userId);
        }
        return roleCache.get(userId, this::loadRoles);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public UserProfile register(String username, String nickname, long campusId) {
        long userId = ids.nextId();
        jdbc.update("""
                INSERT INTO app_user (id, username, nickname, campus_id, status, rating_avg, rating_count)
                VALUES (?, ?, ?, ?, 'ACTIVE', 0.00, 0)
                """, userId, username, nickname, campusId);
        jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, 'USER')", userId);
        UserProfile profile = new UserProfile(userId, username, nickname, campusId,
                UserProfile.Status.ACTIVE, BigDecimal.ZERO, 0, java.time.Instant.now());
        if (profileCache != null) {
            profileCache.put(userId, Optional.of(profile));
        }
        if (roleCache != null) {
            roleCache.put(userId, Set.of(Role.USER));
        }
        return profile;
    }

    private Optional<UserProfile> loadProfile(long userId) {
        List<UserProfile> rows = jdbc.query("""
                SELECT id, username, nickname, campus_id, status, rating_avg, rating_count, created_at
                  FROM app_user WHERE id = ?
                """, MAPPER, userId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private Set<Role> loadRoles(long userId) {
        List<String> raw = jdbc.queryForList(
                "SELECT role FROM user_role WHERE user_id = ?", String.class, userId);
        Set<Role> roles = new LinkedHashSet<>();
        for (String value : raw) {
            try {
                roles.add(Role.valueOf(value.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ignored) {
                // 未知角色忽略，不阻断鉴权。
            }
        }
        return Set.copyOf(roles);
    }
}
