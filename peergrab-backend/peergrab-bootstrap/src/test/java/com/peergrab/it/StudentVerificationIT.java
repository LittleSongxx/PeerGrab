package com.peergrab.it;

import com.peergrab.core.service.security.StudentVerificationPolicy;
import com.peergrab.core.repository.identity.StudentVerificationRepository;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 学生认证 IT：1001 提交 → 9002 通过 / 驳回；校验 /review 新契约与 /approve、/reject 旧端点并存；
 * 非管理员访问审核接口被 ADMIN_ONLY 拒绝；认证通过后 StudentVerificationPolicy 放行。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"peergrab.mq.enabled=false"})
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class StudentVerificationIT {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired StudentVerificationRepository verificationRepository;
    @Autowired StudentVerificationPolicy verificationPolicy;

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @BeforeEach
    @AfterEach
    void resetPublisherVerification() {
        jdbc.update("DELETE FROM student_verification WHERE user_id = ?", IdentityItSupport.PUBLISHER);
    }

    private String token(long userId, String password) {
        return IdentityItSupport.token(IdentityItSupport.loginByUserId(rest, userId, password));
    }

    @SuppressWarnings("unchecked")
    private long submit(String token, String realName) {
        Map<String, Object> data = IdentityItSupport.data(rest.exchange("/api/student-verifications",
                HttpMethod.POST, new HttpEntity<>(Map.of(
                        "realName", realName, "studentNo", "S1001", "school", "演示大学"), IdentityItSupport.bearerJson(token)), Map.class));
        assertEquals("PENDING", data.get("status"));
        return Long.parseLong(String.valueOf(data.get("id")));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mine(String token) {
        return IdentityItSupport.data(rest.exchange("/api/student-verifications",
                HttpMethod.GET, new HttpEntity<>(IdentityItSupport.bearer(token)), Map.class));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> pendingList(String token) {
        Map<String, Object> data = IdentityItSupport.data(rest.exchange(
                "/api/admin/student-verifications?status=PENDING&size=100",
                HttpMethod.GET, new HttpEntity<>(IdentityItSupport.bearer(token)), Map.class));
        return (List<Map<String, Object>>) data.get("items");
    }

    @Test
    @DisplayName("提交→非管理员被拒→管理员审核通过/驳回→策略联动，覆盖 /review 与旧端点")
    void submit_and_review_flows() {
        String publisherToken = token(IdentityItSupport.PUBLISHER, IdentityItSupport.PUBLISHER_PASSWORD);
        String arbitratorToken = token(IdentityItSupport.ARBITRATOR, IdentityItSupport.ARBITRATOR_PASSWORD);
        String adminToken = token(IdentityItSupport.ADMIN, IdentityItSupport.ADMIN_PASSWORD);

        // 初始：1001 在目录中但没有认证 => 策略不放行
        assertFalse(verificationRepository.isApproved(IdentityItSupport.PUBLISHER));
        assertFalse(verificationPolicy.isEligible(IdentityItSupport.PUBLISHER));

        long verificationId = submit(publisherToken, "测试同学");
        Map<String, Object> mine = mine(publisherToken);
        assertEquals("PENDING", mine.get("status"));
        assertEquals("测试同学", mine.get("realName"));

        // 重复提交（已有待审核）被拒
        var duplicate = rest.exchange("/api/student-verifications", HttpMethod.POST,
                new HttpEntity<>(Map.of("realName", "测试同学", "studentNo", "S1001", "school", "演示大学"),
                        IdentityItSupport.bearerJson(publisherToken)), Map.class);
        assertEquals("VERIFICATION_ALREADY_PENDING", IdentityItSupport.code(duplicate));

        // 非管理员（仲裁员）不能看审核列表
        var byArbitrator = rest.exchange("/api/admin/student-verifications",
                HttpMethod.GET, new HttpEntity<>(IdentityItSupport.bearer(arbitratorToken)), Map.class);
        assertEquals("ADMIN_ONLY", IdentityItSupport.code(byArbitrator));

        // 管理员待审列表包含这条
        assertTrue(pendingList(adminToken).stream()
                        .anyMatch(item -> verificationId == Long.parseLong(String.valueOf(item.get("id")))),
                "管理员待审列表应包含刚提交的认证");

        // 前端统一契约：POST /{id}/review {decision, reason}
        Map<String, Object> approved = IdentityItSupport.data(rest.exchange(
                "/api/admin/student-verifications/" + verificationId + "/review", HttpMethod.POST,
                new HttpEntity<>(Map.of("decision", "APPROVE", "reason", "材料齐全"),
                        IdentityItSupport.bearerJson(adminToken)), Map.class));
        assertEquals("APPROVED", approved.get("status"));
        assertEquals(IdentityItSupport.ADMIN, Long.parseLong(String.valueOf(approved.get("reviewerId"))));
        assertEquals("APPROVED", mine(publisherToken).get("status"));
        assertTrue(verificationRepository.isApproved(IdentityItSupport.PUBLISHER));
        assertTrue(verificationPolicy.isEligible(IdentityItSupport.PUBLISHER),
                "认证通过后 StudentVerificationPolicy 必须放行");

        // 已通过后可重新提交，回到 PENDING；再走旧 /reject 端点（body {comment}）
        long rejectedId = submit(publisherToken, "测试同学二次");
        Map<String, Object> rejected = IdentityItSupport.data(rest.exchange(
                "/api/admin/student-verifications/" + rejectedId + "/reject", HttpMethod.POST,
                new HttpEntity<>(Map.of("comment", "照片模糊"), IdentityItSupport.bearerJson(adminToken)), Map.class));
        assertEquals("REJECTED", rejected.get("status"));
        Map<String, Object> afterReject = mine(publisherToken);
        assertEquals("REJECTED", afterReject.get("status"));
        assertEquals("照片模糊", afterReject.get("reviewComment"));
        assertFalse(verificationPolicy.isEligible(IdentityItSupport.PUBLISHER), "驳回后不应放行");

        // /review 的非法 decision
        long invalidId = submit(publisherToken, "测试同学三次");
        var invalid = rest.exchange("/api/admin/student-verifications/" + invalidId + "/review",
                HttpMethod.POST, new HttpEntity<>(Map.of("decision", "MAYBE"),
                        IdentityItSupport.bearerJson(adminToken)), Map.class);
        assertEquals("INVALID_ARGUMENT", IdentityItSupport.code(invalid));

        // 旧 /approve 端点兼容
        Map<String, Object> legacyApproved = IdentityItSupport.data(rest.exchange(
                "/api/admin/student-verifications/" + invalidId + "/approve", HttpMethod.POST,
                new HttpEntity<>(Map.of("comment", "旧端点通过"), IdentityItSupport.bearerJson(adminToken)), Map.class));
        assertEquals("APPROVED", legacyApproved.get("status"));
    }
}
