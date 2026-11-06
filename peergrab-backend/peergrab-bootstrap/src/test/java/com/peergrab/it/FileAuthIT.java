package com.peergrab.it;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 文件 IT：multipart 上传 → owner 可下载；非 owner 被 ROLE_NOT_ALLOWED；ADMIN 可下载；
 * 内容类型/大小/非法 purpose 校验错误码正确。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"peergrab.mq.enabled=false",
                "spring.servlet.multipart.max-file-size=10MB",
                "spring.servlet.multipart.max-request-size=10MB"})
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class FileAuthIT {

    private static final long MAX_SIZE = 5_242_880L;

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;

    @Value("${peergrab.files.storage-dir:./target/test-files}")
    String storageDir;

    private final List<Long> createdFileIds = new ArrayList<>();

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @AfterEach
    void cleanup() {
        for (long fileId : createdFileIds) {
            List<String> keys = jdbc.queryForList(
                    "SELECT storage_key FROM stored_file WHERE id = ?", String.class, fileId);
            jdbc.update("DELETE FROM stored_file WHERE id = ?", fileId);
            for (String key : keys) {
                try {
                    Files.deleteIfExists(resolveStoragePath(key));
                } catch (Exception ignored) {
                    // 测试目录可能已被清理，忽略。
                }
            }
        }
        createdFileIds.clear();
    }

    private String token(long userId, String password) {
        return IdentityItSupport.token(IdentityItSupport.loginByUserId(rest, userId, password));
    }

    private ResponseEntity<Map> upload(String token, String filename, MediaType partType,
                                       byte[] content, String purpose) {
        ByteArrayResource resource = new ByteArrayResource(content) {
            @Override
            public String getFilename() {
                return filename;
            }
        };
        HttpHeaders partHeaders = new HttpHeaders();
        partHeaders.setContentType(partType);
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", new HttpEntity<>(resource, partHeaders));
        body.add("purpose", purpose);
        HttpHeaders headers = IdentityItSupport.bearer(token);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        return rest.postForEntity("/api/files", new HttpEntity<>(body, headers), Map.class);
    }

    private Path resolveStoragePath(String storageKey) {
        Path base = Paths.get(storageDir);
        if (!base.isAbsolute()) {
            base = Paths.get(System.getProperty("user.dir")).resolve(base);
        }
        return base.resolve(storageKey).normalize();
    }

    @Test
    @DisplayName("上传后 owner/ADMIN 可下载，非 owner 被拒绝")
    void owner_and_admin_can_download_but_others_cannot() {
        String runnerToken = token(IdentityItSupport.RUNNER, IdentityItSupport.RUNNER_PASSWORD);
        String otherToken = token(IdentityItSupport.RUNNER2, IdentityItSupport.RUNNER2_PASSWORD);
        String adminToken = token(IdentityItSupport.ADMIN, IdentityItSupport.ADMIN_PASSWORD);
        byte[] content = "student-card-png-it".getBytes(StandardCharsets.UTF_8);

        var uploaded = upload(runnerToken, "card.png", MediaType.IMAGE_PNG, content, "STUDENT_CARD");
        assertEquals("OK", IdentityItSupport.code(uploaded), "上传应成功: " + uploaded.getBody());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) uploaded.getBody().get("data");
        long fileId = Long.parseLong(String.valueOf(data.get("id")));
        createdFileIds.add(fileId);
        assertEquals("image/png", data.get("contentType"));
        assertEquals(content.length, Integer.parseInt(String.valueOf(data.get("sizeBytes"))));
        assertEquals(64, String.valueOf(data.get("sha256")).length());

        var ownerDownload = rest.exchange("/api/files/" + fileId, HttpMethod.GET,
                new HttpEntity<>(IdentityItSupport.bearer(runnerToken)), byte[].class);
        assertEquals(200, ownerDownload.getStatusCode().value());
        assertArrayEquals(content, ownerDownload.getBody());
        assertTrue(String.valueOf(ownerDownload.getHeaders().getContentType()).startsWith("image/png"));

        var otherDownload = rest.exchange("/api/files/" + fileId, HttpMethod.GET,
                new HttpEntity<>(IdentityItSupport.bearer(otherToken)), Map.class);
        assertEquals("ROLE_NOT_ALLOWED", IdentityItSupport.code(otherDownload),
                "非 owner 且非管理员不能下载");

        var adminDownload = rest.exchange("/api/files/" + fileId, HttpMethod.GET,
                new HttpEntity<>(IdentityItSupport.bearer(adminToken)), byte[].class);
        assertEquals(200, adminDownload.getStatusCode().value());
        assertArrayEquals(content, adminDownload.getBody());
    }

    @Test
    @DisplayName("类型/大小/非法 purpose 校验返回对应错误码")
    void upload_validation_errors() {
        String runnerToken = token(IdentityItSupport.RUNNER, IdentityItSupport.RUNNER_PASSWORD);

        var badType = upload(runnerToken, "evil.txt", MediaType.TEXT_PLAIN,
                "text".getBytes(StandardCharsets.UTF_8), "STUDENT_CARD");
        assertEquals("FILE_TYPE_NOT_ALLOWED", IdentityItSupport.code(badType));

        var tooLarge = upload(runnerToken, "big.png", MediaType.IMAGE_PNG,
                new byte[(int) MAX_SIZE + 1], "STUDENT_CARD");
        assertEquals("FILE_TOO_LARGE", IdentityItSupport.code(tooLarge));

        var badPurpose = upload(runnerToken, "card.png", MediaType.IMAGE_PNG,
                "png".getBytes(StandardCharsets.UTF_8), "NOT_A_PURPOSE");
        assertEquals("INVALID_ARGUMENT", IdentityItSupport.code(badPurpose));
    }
}
