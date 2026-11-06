package com.peergrab.it;

import com.peergrab.domain.identity.ports.PasswordHasherPort;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 身份基础 IT：Flyway V2 + DemoUserInitializer 之后，演示身份可以用 BCrypt 口令登录，
 * 9001/9002 的角色数组正确返回；禁用账号无法登录、也无法用 X-User-Id 后门访问接口。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"peergrab.mq.enabled=false"})
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class IdentityIT {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordHasherPort hasher;

    private final List<Long> createdUserIds = new ArrayList<>();

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @AfterEach
    void cleanup() {
        for (long userId : createdUserIds) {
            jdbc.update("DELETE FROM user_credential WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM user_role WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM app_user WHERE id = ?", userId);
        }
        createdUserIds.clear();
    }

    @Test
    @DisplayName("演示身份可登录，roles[] 与兼容 role 正确；/api/users/me 返回角色")
    void demo_users_login_and_roles_are_returned() {
        Map<String, Object> publisher = IdentityItSupport.loginByUserId(
                rest, IdentityItSupport.PUBLISHER, IdentityItSupport.PUBLISHER_PASSWORD);
        assertEquals("publisher1001", publisher.get("username"));
        assertEquals(List.of("USER"), publisher.get("roles"));
        assertEquals("USER", publisher.get("role"));

        Map<String, Object> arbitrator = IdentityItSupport.loginByUserId(
                rest, IdentityItSupport.ARBITRATOR, IdentityItSupport.ARBITRATOR_PASSWORD);
        assertEquals(List.of("ARBITRATOR"), arbitrator.get("roles"));
        assertEquals("ARBITRATOR", arbitrator.get("role"));

        Map<String, Object> admin = IdentityItSupport.loginByUserId(
                rest, IdentityItSupport.ADMIN, IdentityItSupport.ADMIN_PASSWORD);
        assertEquals(List.of("ADMIN"), admin.get("roles"));
        assertEquals("ADMIN", admin.get("role"));

        // 按用户名登录（新前端只传 username 的路径）
        Map<String, Object> byName = IdentityItSupport.loginByUsername(
                rest, IdentityItSupport.RUNNER_USERNAME, IdentityItSupport.RUNNER_PASSWORD);
        assertEquals("runner2001", byName.get("username"));
        assertEquals(List.of("USER"), byName.get("roles"));

        Map<String, Object> me = IdentityItSupport.data(rest.exchange("/api/users/me",
                HttpMethod.GET, new HttpEntity<>(IdentityItSupport.bearer(
                        IdentityItSupport.token(admin))), Map.class));
        assertEquals("admin9002", me.get("username"));
        assertEquals(List.of("ADMIN"), me.get("roles"));
        assertEquals("ACTIVE", me.get("status"));
    }

    @Test
    @DisplayName("错误口令 / 未知用户 / 空口令均返回 INVALID_CREDENTIALS")
    void wrong_credentials_are_rejected() {
        var wrongPassword = rest.postForEntity("/api/auth/login",
                Map.of("userId", IdentityItSupport.PUBLISHER, "password", "definitely-wrong"),
                Map.class);
        assertEquals("INVALID_CREDENTIALS", IdentityItSupport.code(wrongPassword));

        String unknown = "it_unknown_" + UUID.randomUUID().toString().substring(0, 8);
        var unknownUser = rest.postForEntity("/api/auth/login",
                Map.of("username", unknown, "password", "whatever-pass-123"), Map.class);
        assertEquals("INVALID_CREDENTIALS", IdentityItSupport.code(unknownUser));

        var emptyPassword = rest.postForEntity("/api/auth/login",
                Map.of("userId", IdentityItSupport.ADMIN, "password", ""), Map.class);
        assertEquals("INVALID_CREDENTIALS", IdentityItSupport.code(emptyPassword));
    }

    @Test
    @DisplayName("禁用用户：登录返回 USER_DISABLED，X-User-Id 后门访问接口返回 403")
    void disabled_user_is_rejected_everywhere() {
        long userId = 9_700_000_000L + ThreadLocalRandom.current().nextInt(1_000_000);
        String username = "it_disabled_" + userId;
        createdUserIds.add(userId);
        jdbc.update("""
                INSERT INTO app_user (id, username, nickname, campus_id, status)
                VALUES (?, ?, '禁用用户', 1, 'DISABLED')
                """, userId, username);
        jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, 'USER')", userId);
        jdbc.update("INSERT INTO user_credential (user_id, password_hash) VALUES (?, ?)",
                userId, hasher.hash("disabled-pass-123"));

        var login = rest.postForEntity("/api/auth/login",
                Map.of("username", username, "password", "disabled-pass-123"), Map.class);
        assertEquals("USER_DISABLED", IdentityItSupport.code(login));

        // 测试 yaml 打开 X-User-Id 后门：禁用账号即使被后门认证也必须被拦截。
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.set("X-User-Id", String.valueOf(userId));
        var api = rest.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(403, api.getStatusCode().value(), "禁用用户不允许调用业务接口");
    }
}
