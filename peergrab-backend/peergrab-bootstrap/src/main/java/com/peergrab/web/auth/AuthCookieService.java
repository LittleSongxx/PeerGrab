package com.peergrab.web.auth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * refresh token 的 HttpOnly Cookie 传输层。
 *
 * <p>access token 只放前端内存；refresh token 不暴露给 JavaScript，路径限制到
 * /api/auth，降低 XSS 直接窃取长期凭据的风险。本地 HTTP 开发自动降级为非 Secure；
 * 生产 HTTPS（含 Nginx X-Forwarded-Proto）保持 Secure。</p>
 */
@Component
public class AuthCookieService {

    private final String name;
    private final boolean secure;
    private final String sameSite;
    private final String path;
    private final Duration maxAge;

    /** 单测/非 Spring 构造：与生产默认值一致。 */
    public AuthCookieService() {
        this("peergrab_refresh", true, "Strict", "/api/auth", Duration.ofDays(7));
    }

    public AuthCookieService(@Value("${peergrab.auth.refresh-cookie.name:peergrab_refresh}") String name,
                             @Value("${peergrab.auth.refresh-cookie.secure:true}") boolean secure,
                             @Value("${peergrab.auth.refresh-cookie.same-site:Strict}") String sameSite,
                             @Value("${peergrab.auth.refresh-cookie.path:/api/auth}") String path,
                             @Value("${peergrab.auth.refresh-ttl-minutes:10080}") long refreshTtlMinutes) {
        this(name, secure, sameSite, path, Duration.ofMinutes(Math.max(1, refreshTtlMinutes)));
    }

    public AuthCookieService(String name, boolean secure, String sameSite, String path, Duration maxAge) {
        this.name = (name == null || name.isBlank()) ? "peergrab_refresh" : name;
        this.secure = secure;
        this.sameSite = (sameSite == null || sameSite.isBlank()) ? "Strict" : sameSite;
        this.path = (path == null || path.isBlank()) ? "/api/auth" : path;
        this.maxAge = maxAge == null ? Duration.ofDays(7) : maxAge;
    }

    public String read(HttpServletRequest request) {
        if (request == null || request.getCookies() == null) return null;
        for (Cookie cookie : request.getCookies()) {
            if (name.equals(cookie.getName())) {
                String value = cookie.getValue();
                return value == null || value.isBlank() ? null : value;
            }
        }
        return null;
    }

    public void write(HttpServletResponse response, String refreshToken) {
        write(response, refreshToken, null);
    }

    public void write(HttpServletResponse response, String refreshToken, HttpServletRequest request) {
        if (response == null || refreshToken == null || refreshToken.isBlank()) return;
        ResponseCookie cookie = baseCookie(refreshToken, request)
                .maxAge(maxAge)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public void clear(HttpServletResponse response) {
        clear(response, null);
    }

    public void clear(HttpServletResponse response, HttpServletRequest request) {
        if (response == null) return;
        ResponseCookie cookie = baseCookie("", request)
                .maxAge(Duration.ZERO)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private ResponseCookie.ResponseCookieBuilder baseCookie(String value, HttpServletRequest request) {
        boolean secureCookie = secure && (request == null || request.isSecure()
                || "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto")));
        return ResponseCookie.from(name, value)
                .httpOnly(true)
                .secure(secureCookie)
                .sameSite(sameSite)
                .path(path);
    }
}
