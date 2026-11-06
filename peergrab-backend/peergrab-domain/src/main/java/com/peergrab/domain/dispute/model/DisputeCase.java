package com.peergrab.domain.dispute.model;

import java.time.Instant;
import java.util.Locale;

/**
 * 争议单。一个任务最多一条（数据库 uk_dispute_errand 终裁）。
 *
 * <p>状态机：OPEN --(双方提交证据/仲裁员受理)--> ARBITRATING --(裁决)--> RESOLVED。
 * RESOLVED 是终态，不可逆；争议单本身不持有资金，托管资金仍留在 escrow_order，
 * 由仲裁结果决定放款/退款/部分分账。</p>
 */
public record DisputeCase(
        long id,
        long errandId,
        long campusId,
        long openedBy,
        String reason,
        Status status,
        Instant createdAt,
        Instant updatedAt) {

    public enum Status {
        OPEN,
        ARBITRATING,
        RESOLVED;

        public static Status fromWire(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            if ("ALL".equals(normalized)) {
                return null;
            }
            try {
                return valueOf(normalized);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("status 只能是 OPEN/ARBITRATING/RESOLVED/ALL: " + raw);
            }
        }

        public boolean resolved() {
            return this == RESOLVED;
        }
    }
}
