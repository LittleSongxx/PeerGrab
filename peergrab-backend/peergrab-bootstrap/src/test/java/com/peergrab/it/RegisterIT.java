package com.peergrab.it;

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
 * 注册 IT：POST /api/auth/register 建 USER + BCrypt 凭证；重复用户名被拒；
 * 新注册用户未通过学生认证时抢单返回 STUDENT_NOT_VERIFIED。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"peergrab.mq.enabled=false"})
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class RegisterIT {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;

    private final List<Long> createdUserIds = new ArrayList<>();
    private final List<Long> createdErrandIds = new ArrayList<>();

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @AfterEach
    void cleanup() {
        for (long errandId : createdErrandIds) {
            jdbc.update("DELETE FROM grab_record WHERE errand_id = ?", errandId);
            jdbc.update("DELETE FROM errand_status_log WHERE errand_id = ?", errandId);
            jdbc.update("DELETE FROM escrow_order WHERE errand_id = ?", errandId);
            jdbc.update("DELETE FROM errand WHERE id = ?", errandId);
        }
        createdErrandIds.clear();
        for (long userId : createdUserIds) {
            jdbc.update("DELETE FROM wallet_account WHERE owner_id = ? AND owner_type = 'USER'", userId);
            jdbc.update("DELETE FROM user_credential WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM user_role WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM app_user WHERE id = ?", userId);
        }
        createdUserIds.clear();
    }

    private Map<String, Object> register(String username, String password) {
        return IdentityItSupport.data(rest.postForEntity("/api/auth/register",
                Map.of("username", username, "password", password,
                        "nickname", "注册同学", "campusId", 1), Map.class));
    }

    @Test
    @DisplayName("注册成功：BCrypt 落库 + USER 角色 + 可立即登录；重复用户名/弱口令被拒")
    void register_creates_user_and_rejects_duplicates() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String username = "it_reg_" + suffix;
        Map<String, Object> data = register(username, "register-pass-123");
        long userId = Long.parseLong(String.valueOf(data.get("userId")));
        createdUserIds.add(userId);

        assertEquals(username, data.get("username"));
        assertEquals(List.of("USER"), data.get("roles"));
        assertNotNull(data.get("token"), "注册响应应直接返回 token");
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM app_user WHERE id = ? AND username = ? AND status = 'ACTIVE'
                """, Integer.class, userId, username));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM user_credential WHERE user_id = ? AND password_hash LIKE '$2%'
                """, Integer.class, userId), "密码必须保存为 BCrypt 哈希");
        assertEquals("USER", jdbc.queryForObject(
                "SELECT role FROM user_role WHERE user_id = ?", String.class, userId));

        Map<String, Object> login = IdentityItSupport.loginByUsername(rest, username, "register-pass-123");
        assertEquals(username, login.get("username"));
        assertEquals(List.of("USER"), login.get("roles"));

        var duplicate = rest.postForEntity("/api/auth/register",
                Map.of("username", username, "password", "another-pass-456"), Map.class);
        assertEquals("USERNAME_TAKEN", IdentityItSupport.code(duplicate));

        var weak = rest.postForEntity("/api/auth/register",
                Map.of("username", "it_weak_" + suffix, "password", "123"), Map.class);
        assertEquals("INVALID_ARGUMENT", IdentityItSupport.code(weak));
    }

    @Test
    @DisplayName("新注册用户未完成学生认证时不能抢单（STUDENT_NOT_VERIFIED）")
    void new_user_cannot_grab_before_verification() {
        String username = "it_grab_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        Map<String, Object> registered = register(username, "register-pass-123");
        long userId = Long.parseLong(String.valueOf(registered.get("userId")));
        createdUserIds.add(userId);
        String token = IdentityItSupport.token(registered);

        long errandId = 930_000_000_000L + ThreadLocalRandom.current().nextInt(1_000_000);
        createdErrandIds.add(errandId);
        jdbc.update("""
                INSERT INTO errand (id, campus_id, publisher_id, grabber_id, type, title,
                                    reward_amount, slot_total, slot_taken, status, round, version)
                VALUES (?, 1, ?, NULL, 'DELIVERY', ?, 1000, 1, 0, 'PUBLISHED', 0, 3)
                """, errandId, IdentityItSupport.PUBLISHER, "it_reg_grab_" + errandId);

        var grab = rest.exchange("/api/errands/" + errandId + "/grab", HttpMethod.POST,
                new HttpEntity<>(IdentityItSupport.bearer(token)), Map.class);
        assertEquals("STUDENT_NOT_VERIFIED", IdentityItSupport.code(grab),
                "未认证的新用户抢单必须被学生认证阀门拦住");
    }
}
