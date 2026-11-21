package com.peergrab.it;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"peergrab.auth.mode=jwt", "peergrab.mq.enabled=false"})
@EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class AuthCookieIT {

    @Autowired TestRestTemplate rest;

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @Test
    @DisplayName("refresh token 走 HttpOnly Cookie，且旧 Cookie 不能重放")
    void refreshCookieIsHttpOnlyAndRotates() {
        HttpHeaders loginHeaders = new HttpHeaders();
        loginHeaders.set("X-Forwarded-Proto", "https");
        ResponseEntity<Map> login = rest.exchange("/api/auth/login", HttpMethod.POST,
                new HttpEntity<>(Map.of("userId", 1001L, "password", "integration-publisher-password"),
                        loginHeaders), Map.class);
        assertEquals("OK", login.getBody().get("code"));
        String setCookie = login.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertNotNull(setCookie, "登录必须设置 refresh Cookie");
        assertTrue(setCookie.contains("HttpOnly"), setCookie);
        assertTrue(setCookie.contains("Secure"), setCookie);
        assertTrue(setCookie.contains("SameSite=Strict"), setCookie);
        assertTrue(setCookie.contains("Path=/api/auth"), setCookie);
        String firstCookie = setCookie.split(";", 2)[0];

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Forwarded-Proto", "https");
        headers.add(HttpHeaders.COOKIE, firstCookie);
        ResponseEntity<Map> refreshed = rest.exchange("/api/auth/refresh", HttpMethod.POST,
                new HttpEntity<>(Map.of(), headers), Map.class);
        assertEquals("OK", refreshed.getBody().get("code"));
        assertNotNull(refreshed.getHeaders().getFirst(HttpHeaders.SET_COOKIE));

        ResponseEntity<Map> replay = rest.exchange("/api/auth/refresh", HttpMethod.POST,
                new HttpEntity<>(Map.of(), headers), Map.class);
        assertEquals("UNAUTHORIZED", replay.getBody().get("code"));
    }
}
