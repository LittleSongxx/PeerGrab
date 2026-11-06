package com.peergrab.infrastructure.identity;

import com.peergrab.domain.identity.model.StoredFile;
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
import static org.mockito.Mockito.mock;

/** 本地文件存储单测：写入/读取、sha256、类型与大小校验、路径穿越防护。 */
class LocalFileStorageAdapterTest {

    @TempDir
    Path tempDir;

    private LocalFileStorageAdapter adapter(long maxSize) {
        return new LocalFileStorageAdapter(mock(JdbcTemplate.class),
                new SnowflakeIdGenerator(1), tempDir.toString(), maxSize, "image/png,image/jpeg");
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
    @DisplayName("篡改 storageKey 的路径穿越读取被拒绝")
    void read_rejects_path_traversal() {
        LocalFileStorageAdapter adapter = adapter(1024);
        StoredFile tampered = new StoredFile(1L, 1001L, StoredFile.Purpose.DISPUTE_EVIDENCE,
                "../../etc/passwd", "passwd", "image/png", 10L, "0".repeat(64), null);

        assertEquals(ErrorCode.FILE_NOT_FOUND, assertThrows(BizException.class,
                () -> adapter.read(tampered)).code());
    }
}
