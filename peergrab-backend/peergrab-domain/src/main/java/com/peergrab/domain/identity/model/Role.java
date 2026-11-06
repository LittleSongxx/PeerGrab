package com.peergrab.domain.identity.model;

import java.util.Locale;
import java.util.Optional;

/**
 * 平台角色（RBAC）。
 *
 * <p>职责分离：USER 是唯一可参与交易的普通角色；ARBITRATOR 只处理争议；
 * ADMIN 只做审核与运维。仲裁员/管理员同样可以登录和查看，但不得发布、抢单、履约，
 * 否则会出现“自己裁决自己”的利益冲突。</p>
 */
public enum Role {

    USER,
    ARBITRATOR,
    ADMIN;

    public static Optional<Role> fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(valueOf(raw.trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
