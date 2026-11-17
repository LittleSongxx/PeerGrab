package com.peergrab.domain.identity.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;

/**
 * 学生认证档案。一个用户只有一条活跃记录（uk_verification_user），
 * 重新提交会覆盖旧记录并回到 PENDING，等待管理员审核。
 */
public record StudentVerification(
        long id,
        long userId,
        long campusId,
        String realName,
        String studentNo,
        String school,
        Long evidenceFileId,
        BigDecimal gpsLat,
        BigDecimal gpsLng,
        Integer gpsDistanceM,
        Status status,
        Long reviewerId,
        String reviewComment,
        Instant reviewedAt,
        Instant createdAt) {

    public enum Status {
        PENDING,
        APPROVED,
        REJECTED;

        public static Status fromWire(String raw) {
            if (raw == null || raw.isBlank()) {
                return PENDING;
            }
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return PENDING;
            }
        }
    }

    public boolean approved() {
        return status == Status.APPROVED;
    }

    public boolean pending() {
        return status == Status.PENDING;
    }
}
