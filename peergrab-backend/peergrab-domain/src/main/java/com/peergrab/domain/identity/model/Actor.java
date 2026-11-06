package com.peergrab.domain.identity.model;

import java.util.Objects;
import java.util.Set;

/**
 * 一次请求/一次登录解析出的操作者快照：身份 + 角色 + 可用状态。
 * 角色是集合而不是单值，未来可以叠加多角色（例如同时是 USER 与 ADMIN）。
 */
public record Actor(
        long userId,
        String username,
        String nickname,
        Set<Role> roles,
        UserProfile.Status status) {

    public Actor {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        status = status == null ? UserProfile.Status.DISABLED : status;
    }

    public boolean hasRole(Role role) {
        return roles.contains(Objects.requireNonNull(role));
    }

    public boolean active() {
        return status == UserProfile.Status.ACTIVE;
    }

    /** 可参与交易：ACTIVE 且只有 USER 角色。 */
    public boolean tradable() {
        return active()
                && roles.contains(Role.USER)
                && !roles.contains(Role.ARBITRATOR)
                && !roles.contains(Role.ADMIN);
    }

    public boolean admin() {
        return hasRole(Role.ADMIN);
    }

    public boolean arbitrator() {
        return hasRole(Role.ARBITRATOR);
    }
}
