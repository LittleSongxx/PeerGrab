package com.peergrab.it;

import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** 身份类 IT 的共享常量与 HTTP 辅助方法（不是测试类，不参与 surefire 匹配）。 */
final class IdentityItSupport {

    static final long PUBLISHER = 1001L;
    static final long RUNNER = 2001L;
    static final long RUNNER2 = 2002L;
    static final long ARBITRATOR = 9001L;
    static final long ADMIN = 9002L;

    static final String PUBLISHER_USERNAME = "publisher1001";
    static final String RUNNER_USERNAME = "runner2001";
    static final String ARBITRATOR_USERNAME = "arbitrator9001";
    static final String ADMIN_USERNAME = "admin9002";

    static final String PUBLISHER_PASSWORD = "integration-publisher-password";
    static final String RUNNER_PASSWORD = "integration-runner-2001-password";
    static final String RUNNER2_PASSWORD = "integration-runner-2002-password";
    static final String ARBITRATOR_PASSWORD = "integration-arbitrator-password";
    static final String ADMIN_PASSWORD = "integration-admin-password";

    private IdentityItSupport() {
    }

    static Map<String, Object> loginByUsername(TestRestTemplate rest, String username, String password) {
        var response = rest.postForEntity("/api/auth/login",
                Map.of("username", username, "password", password), Map.class);
        return data(response);
    }

    static Map<String, Object> loginByUserId(TestRestTemplate rest, long userId, String password) {
        var response = rest.postForEntity("/api/auth/login",
                Map.of("userId", userId, "password", password), Map.class);
        return data(response);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> data(ResponseEntity<Map> response) {
        assertEquals(200, response.getStatusCode().value(), "HTTP 状态应为 200");
        assertNotNull(response.getBody(), "响应体不能为空");
        assertEquals("OK", response.getBody().get("code"), "业务码应为 OK，实际: " + response.getBody());
        return (Map<String, Object>) response.getBody().get("data");
    }

    static String token(Map<String, Object> loginData) {
        Object token = loginData.get("token");
        assertNotNull(token, "登录响应必须包含 token");
        return String.valueOf(token);
    }

    static HttpHeaders bearer(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }

    static HttpHeaders bearerJson(String token) {
        HttpHeaders headers = bearer(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    static String code(ResponseEntity<Map> response) {
        return response.getBody() == null ? null : String.valueOf(response.getBody().get("code"));
    }
}
