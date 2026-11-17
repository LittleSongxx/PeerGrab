package com.peergrab.domain.identity.ports;

import com.peergrab.domain.identity.model.Role;
import com.peergrab.domain.identity.model.UserProfile;

import java.util.Optional;
import java.util.Set;

/**
 * 用户目录端口：身份真值在 MySQL（app_user / user_role）。
 *
 * <p>实现方允许做短 TTL（peergrab.auth.actor-cache-ms）的本地缓存，
 * 用于每请求都需要的“状态 + 角色”解析；禁用/改角色最坏延迟等于该 TTL。</p>
 */
public interface UserDirectoryPort {

    Optional<UserProfile> findById(long userId);

    Optional<UserProfile> findByUsername(String username);

    boolean exists(long userId);

    /** 账号当前是否可用（ACTIVE）。不存在/禁用都返回 false。 */
    default boolean isActive(long userId) {
        return findById(userId).map(UserProfile::active).orElse(false);
    }

    Set<Role> rolesOf(long userId);

    /** 注册新用户并授予 USER 角色，返回新建档案。用户名重复由实现方抛 DuplicateKeyException。 */
    UserProfile register(String username, String nickname, long campusId);
}
