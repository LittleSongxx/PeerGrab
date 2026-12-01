package com.peergrab.web.auth;


import com.peergrab.core.service.identity.AuthSessionService;
import com.peergrab.core.model.identity.Actor;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.service.identity.LoginService;
import com.peergrab.core.service.identity.RegisterService;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 登录 / 注册 / 刷新 / 登出。登录与刷新不走 AuthInterceptor（登录时还没有 token，
 * 注册同理，刷新时 access token 可能已过期），由 WebConfig 的 excludePathPatterns 排除。
 *
 * <p>登录身份真值是 app_user + user_credential（BCrypt），不再使用固定演示口令。
 * access token 走响应 body 供前端内存保存；refresh token 走 HttpOnly Cookie，
 * 不再交给 JavaScript 存储。响应仍保留 roles[] 与兼容字段 role。</p>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthSessionService sessions;
    private final LoginService loginService;
    private final RegisterService registerService;
    private final LoginAttemptGuard loginAttemptGuard;
    private final AuthCookieService cookies;

    @Autowired
    public AuthController(AuthSessionService sessions,
                          LoginService loginService,
                          RegisterService registerService,
                          LoginAttemptGuard loginAttemptGuard,
                          AuthCookieService cookies) {
        this.sessions = sessions;
        this.loginService = loginService;
        this.registerService = registerService;
        this.loginAttemptGuard = loginAttemptGuard;
        this.cookies = cookies;
    }

    /** 单测/非 Spring 构造：使用默认 Cookie 策略，不写响应头。 */
    public AuthController(AuthSessionService sessions,
                          LoginService loginService,
                          RegisterService registerService,
                          LoginAttemptGuard loginAttemptGuard) {
        this(sessions, loginService, registerService, loginAttemptGuard, new AuthCookieService());
    }

    /** username 与 userId 二选一；password 必填。userId 保留以兼容旧客户端。 */
    public record LoginRequest(Long userId, String username, String password) {
    }

    public record RegisterRequest(String username, String password, String nickname, Long campusId) {
    }

    public record RefreshRequest(String refreshToken) {
    }

    public record LogoutRequest(String refreshToken) {
    }

    /** 单测/内部调用便捷入口：无请求上下文时以 "unknown" 作为限速维度。 */
    Result<Map<String, Object>> login(LoginRequest req) {
        return login(req, null, null);
    }

    @PostMapping("/login")
    public Result<Map<String, Object>> login(@RequestBody LoginRequest req,
                                             HttpServletRequest request,
                                             HttpServletResponse response) {
        String attemptKey = LoginAttemptGuard.clientIp(request) + "|" + attemptIdentity(req);
        if (!loginAttemptGuard.allow(attemptKey)) {
            return Result.fail(ErrorCode.TOO_MANY_ATTEMPTS);
        }
        LoginService.Authenticated authenticated;
        try {
            authenticated = loginService.authenticate(new LoginService.Command(
                    req == null ? null : req.username(),
                    req == null ? null : req.userId(),
                    req == null ? null : req.password()));
        } catch (BizException e) {
            loginAttemptGuard.recordFailure(attemptKey);
            return Result.fail(e.code());
        }
        loginAttemptGuard.recordSuccess(attemptKey);
        return issueTokens(authenticated, response, request);
    }

    /** 单测便捷入口。 */
    Result<Map<String, Object>> register(RegisterRequest req) {
        return register(req, null, null);
    }

    @PostMapping("/register")
    public Result<Map<String, Object>> register(@RequestBody RegisterRequest req,
                                                HttpServletRequest request,
                                                HttpServletResponse response) {
        UserProfile profile = registerService.register(new RegisterService.Command(
                req == null ? null : req.username(),
                req == null ? null : req.password(),
                req == null ? null : req.nickname(),
                req == null ? null : req.campusId()));
        Actor actor = new Actor(profile.id(), profile.username(), profile.nickname(),
                Set.of(Role.USER), profile.status());
        return issueTokens(new LoginService.Authenticated(actor, Role.USER.name()), response, request);
    }

    /** 单测便捷入口。 */
    Result<Map<String, Object>> refresh(RefreshRequest req) {
        return refresh(req, null, null);
    }

    @PostMapping("/refresh")
    public Result<Map<String, Object>> refresh(@RequestBody(required = false) RefreshRequest req,
                                               HttpServletRequest request,
                                               HttpServletResponse response) {
        String supplied = req == null ? null : req.refreshToken();
        String cookieToken = cookies.read(request);
        String token = supplied == null || supplied.isBlank() ? cookieToken : supplied;
        boolean cookieFlow = (supplied == null || supplied.isBlank()) && cookieToken != null;
        String refreshToken = token;
        return sessions.refresh(refreshToken)
                .map(data -> {
                    Object rotated = data.get("refreshToken");
                    if (rotated instanceof String value) {
                        cookies.write(response, value, request);
                    }
                    if (cookieFlow) {
                        // HttpOnly Cookie 流程不能把轮换后的 refresh token 再返回给 JS，
                        // 否则 XSS 仍可通过 refresh 响应窃取长期凭据。
                        data = new LinkedHashMap<>(data);
                        data.remove("refreshToken");
                    }
                    return Result.ok(data);
                })
                .orElseGet(() -> Result.fail(ErrorCode.UNAUTHORIZED));
    }

    /** 单测便捷入口。 */
    Result<Void> logout(String authorization, LogoutRequest req) {
        return logout(authorization, req, null, null);
    }

    @PostMapping("/logout")
    public Result<Void> logout(@RequestHeader(value = "Authorization", required = false) String auth,
                               @RequestBody(required = false) LogoutRequest req,
                               HttpServletRequest request,
                               HttpServletResponse response) {
        String accessToken = auth != null && auth.startsWith("Bearer ") ? auth.substring(7).trim() : null;
        String refreshToken = req == null ? null : req.refreshToken();
        if (refreshToken == null || refreshToken.isBlank()) {
            refreshToken = cookies.read(request);
        }
        boolean loggedOut = sessions.logout(accessToken, refreshToken);
        cookies.clear(response, request);
        return loggedOut ? Result.ok(null) : Result.fail(ErrorCode.UNAUTHORIZED);
    }

    private Result<Map<String, Object>> issueTokens(LoginService.Authenticated authenticated,
                                                    HttpServletResponse response,
                                                    HttpServletRequest request) {
        Map<String, Object> data = sessions.issueTokens(authenticated);
        Object refresh = data.get("refreshToken");
        if (refresh instanceof String token) {
            cookies.write(response, token, request);
        }
        return Result.ok(data);
    }

    private static String attemptIdentity(LoginRequest req) {
        if (req == null) {
            return "null";
        }
        if (req.username() != null && !req.username().isBlank()) {
            return req.username().trim();
        }
        return req.userId() == null ? "null" : String.valueOf(req.userId());
    }
}
