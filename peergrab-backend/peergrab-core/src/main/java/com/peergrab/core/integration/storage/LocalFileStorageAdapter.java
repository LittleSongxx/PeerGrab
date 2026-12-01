package com.peergrab.core.integration.storage;

import com.peergrab.core.model.identity.StoredFile;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 本地磁盘文件存储：元数据写 stored_file，文件本体写 storage-dir。
 *
 * <p>安全边界：大小上限、内容类型白名单、sha256 落库、storage_key 由服务端生成
 * （不接受客户端路径），读取时再次做父目录包含检查，杜绝路径穿越。</p>
 */
@Component
public class LocalFileStorageAdapter implements FileStorage {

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

    private static final Pattern GENERATED_FILE = Pattern.compile("([1-9][0-9]{0,18})(?:\\.[a-z0-9]{1,8})?");
    private static final Pattern DATE_DIR = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

    private final JdbcTemplate jdbc;
    private final SnowflakeIdGenerator ids;
    private final Path baseDir;
    private final long maxSizeBytes;
    private final long minFreeBytes;
    private final Set<String> allowedContentTypes;
    private Stream<Path> sweepStream;
    private Iterator<Path> sweepEntries;
    private Instant nextSweep = Instant.EPOCH;

    public LocalFileStorageAdapter(JdbcTemplate jdbc,
                                   SnowflakeIdGenerator ids,
                                   @Value("${peergrab.files.storage-dir:./data/files}") String storageDir,
                                   @Value("${peergrab.files.max-size-bytes:5242880}") long maxSizeBytes,
                                   @Value("${peergrab.files.allowed-content-types:image/jpeg,image/png,application/pdf}")
                                   String allowedContentTypes,
                                   @Value("${peergrab.files.min-free-bytes:67108864}") long minFreeBytes) {
        this.jdbc = jdbc;
        this.ids = ids;
        this.baseDir = Paths.get(storageDir == null || storageDir.isBlank() ? "./data/files" : storageDir)
                .toAbsolutePath().normalize();
        this.maxSizeBytes = Math.max(1, maxSizeBytes);
        this.minFreeBytes = Math.max(0, minFreeBytes);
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
        String sha256 = sha256Hex(content);
        boolean created = false;
        try {
            Files.createDirectories(target.getParent());
            if (Files.getFileStore(target.getParent()).getUsableSpace() - content.length < minFreeBytes) {
                throw new BizException(ErrorCode.FILE_STORAGE_FULL);
            }
            Files.createFile(target);
            created = true;
            Files.write(target, content, StandardOpenOption.WRITE);
        } catch (IOException e) {
            if (created) removeFile(target);
            log.error("文件写入失败 storageKey={}", storageKey, e);
            throw new IllegalStateException("文件写入失败", e);
        }

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) removeFile(target);
                }
            });
        }
        String safeName = truncate(originalName == null ? "" : originalName, 128);
        try {
            jdbc.update("""
                    INSERT INTO stored_file
                        (id, owner_id, purpose, storage_key, original_name, content_type, size_bytes, sha256)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, fileId, ownerId, purpose.name(), storageKey,
                    safeName.isEmpty() ? null : safeName, normalizedType, content.length, sha256);
        } catch (DataIntegrityViolationException | BadSqlGrammarException failure) {
            // Only definitive SQL rejection permits immediate cleanup; ambiguous writes are swept later.
            try {
                if (!hasReferences(fileId)) removeFile(target);
            } catch (RuntimeException lookupFailure) {
                failure.addSuppressed(lookupFailure);
            }
            throw failure;
        }
        return new StoredFile(fileId, ownerId, purpose, storageKey,
                safeName.isEmpty() ? null : safeName, normalizedType, content.length, sha256, Instant.now());
    }

    private boolean hasReferences(long id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM stored_file WHERE id = ?)
                    OR EXISTS (SELECT 1 FROM student_verification WHERE evidence_file_id = ?)
                    OR EXISTS (SELECT 1 FROM dispute_evidence WHERE file_id = ?)
                """, Boolean.class, id, id, id));
    }

    /** Sweep only files produced by this adapter, from the API process that owns the storage volume. */
    public synchronized int sweepOrphans(Instant cutoff, int maxEntries) {
        Instant now = Instant.now();
        if (now.isBefore(nextSweep) || !Files.isDirectory(baseDir, LinkOption.NOFOLLOW_LINKS)) return 0;
        int removed = 0;
        try {
            if (sweepEntries == null) {
                sweepStream = Files.walk(baseDir, 3);
                sweepEntries = sweepStream.iterator();
            }
            for (int scanned = 0; scanned < maxEntries && sweepEntries.hasNext(); scanned++) {
                Path path = sweepEntries.next();
                Path relative = baseDir.relativize(path);
                if (relative.getNameCount() != 3
                        || !Set.of("student_card", "dispute_evidence").contains(relative.getName(0).toString())
                        || !DATE_DIR.matcher(relative.getName(1).toString()).matches()) continue;
                var match = GENERATED_FILE.matcher(relative.getFileName().toString());
                if (!match.matches()) continue;
                long id;
                try {
                    id = Long.parseLong(match.group(1));
                } catch (NumberFormatException invalid) {
                    continue;
                }
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (java.nio.file.NoSuchFileException concurrentRemoval) {
                    continue;
                }
                if (attrs.isRegularFile() && attrs.lastModifiedTime().toInstant().isBefore(cutoff)
                        && !hasReferences(id) && removeFile(path)) removed++;
            }
            if (!sweepEntries.hasNext()) {
                closeSweep();
                nextSweep = now.plusSeconds(3600);
            }
        } catch (IOException | RuntimeException failure) {
            closeSweep();
            log.warn("孤儿文件清理暂缓 storageDir={}", baseDir, failure);
        }
        return removed;
    }

    @PreDestroy
    synchronized void closeSweep() {
        if (sweepStream != null) sweepStream.close();
        sweepStream = null;
        sweepEntries = null;
    }

    private static boolean removeFile(Path target) {
        try {
            return Files.deleteIfExists(target);
        } catch (IOException | SecurityException failure) {
            log.warn("文件清理失败 path={}", target, failure);
            return false;
        }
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
