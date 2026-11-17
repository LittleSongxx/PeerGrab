package com.peergrab.infrastructure.identity;

import com.peergrab.domain.identity.model.StoredFile;
import com.peergrab.domain.identity.ports.FileStoragePort;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 本地磁盘文件存储：元数据写 stored_file，文件本体写 storage-dir。
 *
 * <p>安全边界：大小上限、内容类型白名单、sha256 落库、storage_key 由服务端生成
 * （不接受客户端路径），读取时再次做父目录包含检查，杜绝路径穿越。</p>
 */
@Component
public class LocalFileStorageAdapter implements FileStoragePort {

    private static final Logger log = LoggerFactory.getLogger(LocalFileStorageAdapter.class);

    private static final RowMapper<StoredFile> MAPPER = (rs, rowNum) -> new StoredFile(
            rs.getLong("id"),
            rs.getLong("owner_id"),
            StoredFile.Purpose.fromWire(rs.getString("purpose")).orElse(StoredFile.Purpose.STUDENT_CARD),
            rs.getString("storage_key"),
            rs.getString("original_name"),
            rs.getString("content_type"),
            rs.getLong("size_bytes"),
            rs.getString("sha256"),
            rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;
    private final SnowflakeIdGenerator ids;
    private final Path baseDir;
    private final long maxSizeBytes;
    private final Set<String> allowedContentTypes;

    public LocalFileStorageAdapter(JdbcTemplate jdbc,
                                   SnowflakeIdGenerator ids,
                                   @Value("${peergrab.files.storage-dir:./data/files}") String storageDir,
                                   @Value("${peergrab.files.max-size-bytes:5242880}") long maxSizeBytes,
                                   @Value("${peergrab.files.allowed-content-types:image/jpeg,image/png,application/pdf}")
                                   String allowedContentTypes) {
        this.jdbc = jdbc;
        this.ids = ids;
        this.baseDir = Paths.get(storageDir == null || storageDir.isBlank() ? "./data/files" : storageDir)
                .toAbsolutePath().normalize();
        this.maxSizeBytes = Math.max(1, maxSizeBytes);
        this.allowedContentTypes = Set.copyOf(List.of(allowedContentTypes.split(",")).stream()
                .map(LocalFileStorageAdapter::normalizeContentType)
                .filter(s -> !s.isEmpty())
                .toList());
    }

    @Override
    public StoredFile store(long ownerId, StoredFile.Purpose purpose, String originalName,
                            String contentType, byte[] content) {
        if (purpose == null) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "purpose 必填");
        }
        if (content == null || content.length == 0) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "文件内容为空");
        }
        if (content.length > maxSizeBytes) {
            throw new BizException(ErrorCode.FILE_TOO_LARGE, "size=" + content.length + " max=" + maxSizeBytes);
        }
        String normalizedType = normalizeContentType(contentType);
        if (!allowedContentTypes.contains(normalizedType)) {
            throw new BizException(ErrorCode.FILE_TYPE_NOT_ALLOWED, "type=" + contentType);
        }

        long fileId = ids.nextId();
        String extension = extensionOf(originalName);
        String storageKey = purpose.name().toLowerCase(Locale.ROOT) + "/"
                + LocalDate.now() + "/" + fileId + (extension.isEmpty() ? "" : "." + extension);
        Path target = baseDir.resolve(storageKey).normalize();
        if (!target.startsWith(baseDir)) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "非法存储路径");
        }
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, content);
        } catch (IOException e) {
            log.error("文件写入失败 storageKey={}", storageKey, e);
            throw new IllegalStateException("文件写入失败", e);
        }

        String sha256 = sha256Hex(content);
        String safeName = truncate(originalName == null ? "" : originalName, 128);
        jdbc.update("""
                INSERT INTO stored_file
                    (id, owner_id, purpose, storage_key, original_name, content_type, size_bytes, sha256)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, fileId, ownerId, purpose.name(), storageKey,
                safeName.isEmpty() ? null : safeName, normalizedType, content.length, sha256);
        return new StoredFile(fileId, ownerId, purpose, storageKey,
                safeName.isEmpty() ? null : safeName, normalizedType, content.length, sha256, Instant.now());
    }

    @Override
    public Optional<StoredFile> findMetadata(long id) {
        List<StoredFile> rows = jdbc.query("""
                SELECT id, owner_id, purpose, storage_key, original_name, content_type, size_bytes, sha256, created_at
                  FROM stored_file WHERE id = ?
                """, MAPPER, id);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public byte[] read(StoredFile file) {
        Path target = baseDir.resolve(file.storageKey()).normalize();
        if (!target.startsWith(baseDir)) {
            throw new BizException(ErrorCode.FILE_NOT_FOUND, "id=" + file.id());
        }
        try {
            return Files.readAllBytes(target);
        } catch (IOException e) {
            throw new BizException(ErrorCode.FILE_NOT_FOUND, "id=" + file.id());
        }
    }

    private static String normalizeContentType(String contentType) {
        if (contentType == null) {
            return "";
        }
        int semicolon = contentType.indexOf(';');
        String value = semicolon >= 0 ? contentType.substring(0, semicolon) : contentType;
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String extensionOf(String originalName) {
        if (originalName == null) {
            return "";
        }
        int dot = originalName.lastIndexOf('.');
        if (dot < 0 || dot == originalName.length() - 1) {
            return "";
        }
        String ext = originalName.substring(dot + 1).toLowerCase(Locale.ROOT);
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < ext.length() && safe.length() < 8; i++) {
            char c = ext.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                safe.append(c);
            }
        }
        return safe.toString();
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String sha256Hex(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
