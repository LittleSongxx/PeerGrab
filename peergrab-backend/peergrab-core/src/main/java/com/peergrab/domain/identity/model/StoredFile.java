package com.peergrab.domain.identity.model;

import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

/**
 * 上传文件元数据。文件本体放在本地磁盘（peergrab.files.storage-dir），
 * 数据库只存 storage_key / 哈希 / 类型 / 大小，便于以后切换对象存储。
 */
public record StoredFile(
        long id,
        long ownerId,
        Purpose purpose,
        String storageKey,
        String originalName,
        String contentType,
        long sizeBytes,
        String sha256,
        Instant createdAt) {

    public enum Purpose {
        STUDENT_CARD,
        DISPUTE_EVIDENCE;

        public static Optional<Purpose> fromWire(String raw) {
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

    public boolean ownedBy(long userId) {
        return ownerId == userId;
    }
}
