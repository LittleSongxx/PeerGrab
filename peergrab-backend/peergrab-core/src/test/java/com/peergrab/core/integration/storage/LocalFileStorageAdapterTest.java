package com.peergrab.core.integration.storage;

import com.peergrab.core.model.identity.StoredFile;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 本地文件存储单测：写入/读取、sha256、类型与大小校验、路径穿越防护。 */
class LocalFileStorageAdapterTest {

    @TempDir
    Path tempDir;

    private LocalFileStorageAdapter adapter(long maxSize) {
        return new LocalFileStorageAdapter(mock(JdbcTemplate.class),
                new SnowflakeIdGenerator(1), tempDir.toString(), maxSize, "image/png,image/jpeg", 0);
    }

    @Test
    @DisplayName("存储后文件落盘、元数据带 sha256，且可原样读回")
    void store_then_read_round_trip() throws Exception {
        LocalFileStorageAdapter adapter = adapter(1024);
        byte[] content = "student-card-image".getBytes(StandardCharsets.UTF_8);

        StoredFile stored = adapter.store(2001L, StoredFile.Purpose.STUDENT_CARD,
                "card.png", "image/png; charset=binary", content);

        assertEquals(2001L, stored.ownerId());
        assertEquals(StoredFile.Purpose.STUDENT_CARD, stored.purpose());
        assertEquals("image/png", stored.contentType());
        assertEquals(content.length, stored.sizeBytes());
        assertEquals(64, stored.sha256().length());
        assertTrue(stored.storageKey().startsWith("student_card/"));
        assertTrue(stored.storageKey().endsWith(".png"));
        Path written = tempDir.resolve(stored.storageKey());
        assertTrue(Files.exists(written));
        assertArrayEquals(content, Files.readAllBytes(written));
        assertArrayEquals(content, adapter.read(stored));
    }

    @Test
    @DisplayName("内容类型白名单、大小上限、空文件均在写盘前拒绝")
    void rejects_illegal_uploads() {
        LocalFileStorageAdapter adapter = adapter(16);
        byte[] small = "abc".getBytes(StandardCharsets.UTF_8);

        assertEquals(ErrorCode.FILE_TYPE_NOT_ALLOWED, assertThrows(BizException.class,
                () -> adapter.store(1001L, StoredFile.Purpose.STUDENT_CARD,
                        "x.exe", "application/x-msdownload", small)).code());
        byte[] tooBig = new byte[32];
        assertEquals(ErrorCode.FILE_TOO_LARGE, assertThrows(BizException.class,
                () -> adapter.store(1001L, StoredFile.Purpose.STUDENT_CARD,
                        "x.png", "image/png", tooBig)).code());
        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(BizException.class,
                () -> adapter.store(1001L, StoredFile.Purpose.STUDENT_CARD,
                        "x.png", "image/png", new byte[0])).code());
    }

    @Test
    void failedMetadataInsertRemovesTheNewFile() throws Exception {
        var db = mock(JdbcTemplate.class);
        when(db.update(anyString(), any(Object[].class))).thenThrow(
                new org.springframework.dao.DataIntegrityViolationException("simulated metadata error"));
        var adapter = new LocalFileStorageAdapter(db, new SnowflakeIdGenerator(1),
                tempDir.toString(), 1024, "image/png", 0);
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> adapter.store(
                1001L, StoredFile.Purpose.STUDENT_CARD, "card.png", "image/png", new byte[]{1}));
        try (var files = Files.walk(tempDir)) {
            assertEquals(0, files.filter(Files::isRegularFile).count());
        }
    }

    @Test
    void uncertainMetadataCommitWaitsForTheSweep() throws Exception {
        var db = mock(JdbcTemplate.class);
        when(db.update(anyString(), any(Object[].class))).thenThrow(
                new org.springframework.dao.DataAccessResourceFailureException("metadata acknowledgement lost"));
        var adapter = new LocalFileStorageAdapter(db, new SnowflakeIdGenerator(1),
                tempDir.toString(), 1024, "image/png", 0);
        assertThrows(org.springframework.dao.DataAccessResourceFailureException.class, () -> adapter.store(
                1001L, StoredFile.Purpose.STUDENT_CARD, "card.png", "image/png", new byte[]{1}));
        try (var files = Files.walk(tempDir)) {
            assertEquals(1, files.filter(Files::isRegularFile).count());
        }
        assertEquals(1, adapter.sweepOrphans(java.time.Instant.now().plusSeconds(1), 100));
    }

    @Test
    void rolledBackUploadRemovesItsFile() {
        var db = mock(JdbcTemplate.class);
        var adapter = new LocalFileStorageAdapter(db, new SnowflakeIdGenerator(1),
                tempDir.toString(), 1024, "image/png", 0);
        var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:attachment_rollback", "sa", "");
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        StoredFile upload = transaction.execute(status -> {
            StoredFile file = adapter.store(1001L, StoredFile.Purpose.DISPUTE_EVIDENCE, "evidence.png", "image/png", new byte[]{1});
            assertTrue(Files.isRegularFile(tempDir.resolve(file.storageKey())));
            status.setRollbackOnly();
            return file;
        });
        assertNotNull(upload);
        assertFalse(Files.exists(tempDir.resolve(upload.storageKey())));
    }

    @Test
    void sweepPreservesRecentFilesAndDatabaseReferences() throws Exception {
        var db = mock(JdbcTemplate.class);
        when(db.queryForObject(anyString(), eq(Boolean.class), eq(102L), eq(102L), eq(102L))).thenReturn(true);
        var adapter = new LocalFileStorageAdapter(db, new SnowflakeIdGenerator(1),
                tempDir.toString(), 1024, "image/png", 0);
        Path folder = Files.createDirectories(tempDir.resolve("student_card/2025-01-01"));
        Path orphan = Files.write(folder.resolve("101.png"), new byte[]{1});
        Path referenced = Files.write(folder.resolve("102.png"), new byte[]{2});
        Path recent = Files.write(folder.resolve("103.png"), new byte[]{3});
        var old = java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(120));
        Files.setLastModifiedTime(orphan, old);
        Files.setLastModifiedTime(referenced, old);
        assertEquals(1, adapter.sweepOrphans(java.time.Instant.now().minusSeconds(60), 100));
        assertFalse(Files.exists(orphan));
        assertTrue(Files.isRegularFile(referenced));
        assertTrue(Files.isRegularFile(recent));
    }

    @Test
    void volumeReserveRejectsUploadBeforeFileCreation() {
        var adapter = new LocalFileStorageAdapter(mock(JdbcTemplate.class), new SnowflakeIdGenerator(1),
                tempDir.toString(), 1024, "image/png", Long.MAX_VALUE);
        BizException error = assertThrows(BizException.class, () -> adapter.store(
                1001L, StoredFile.Purpose.STUDENT_CARD, "card.png", "image/png", new byte[]{1}));
        assertEquals(ErrorCode.FILE_STORAGE_FULL, error.code());
    }

    @Test
    @DisplayName("篡改 storageKey 的路径穿越读取被拒绝")
    void read_rejects_path_traversal() {
        LocalFileStorageAdapter adapter = adapter(1024);
        StoredFile tampered = new StoredFile(1L, 1001L, StoredFile.Purpose.DISPUTE_EVIDENCE,
                "../../etc/passwd", "passwd", "image/png", 10L, "0".repeat(64), null);

        assertEquals(ErrorCode.FILE_NOT_FOUND, assertThrows(BizException.class,
                () -> adapter.read(tampered)).code());
    }
}
