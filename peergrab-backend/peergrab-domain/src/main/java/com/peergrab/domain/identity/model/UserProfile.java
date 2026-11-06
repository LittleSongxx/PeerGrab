package com.peergrab.domain.identity.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;

/**
 * 平台用户档案。登录凭证、角色分别存放于 user_credential / user_role，
 * 聚合根只表达“这个人是谁、是否可用、口碑如何”。
 */
public record UserProfile(
        long id,
        String username,
        String nickname,
        long campusId,
        Status status,
        BigDecimal ratingAvg,
        int ratingCount,
        Instant createdAt) {

    public enum Status {
        ACTIVE,
        DISABLED;

        public static Status fromWire(String raw) {
            if (raw == null || raw.isBlank()) {
                return DISABLED;
            }
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return DISABLED;
            }
        }
    }

    /** 只有 ACTIVE 用户允许登录与调用接口。 */
    public boolean active() {
        return status == Status.ACTIVE;
    }
}
