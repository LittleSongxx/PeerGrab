package com.peergrab.web.auth;


import com.peergrab.core.integration.auth.AuthTokenProvider;
import com.peergrab.core.integration.auth.RefreshTokenProvider;
import com.peergrab.core.model.identity.Actor;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.service.identity.LoginService;
import com.peergrab.core.service.identity.RegisterService;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import jakarta.servlet.http.HttpServletRequest;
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
 * 响应同时返回 roles[]（新前端）与 role（兼容只认单角色的旧前端）。</p>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthTokenProvider authPort;
    private final LoginService loginUseCase;
    private final RegisterService registerUseCase;
    private final LoginAttemptGuard loginAttemptGuard;

    @Autowired
    public AuthController(AuthTokenProvider authPort,
                          LoginService loginUseCase,
                          RegisterService registerUseCase,
                          LoginAttemptGuard loginAttemptGuard) {
        this.authPort = authPort;
        this.loginUseCase = loginUseCase;
        this.registerUseCase = registerUseCase;
        this.loginAttemptGuard = loginAttemptGuard;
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
        return login(req, null);
    }

    @PostMapping("/login")
    public Result<Map<String, Object>> login(@RequestBody LoginRequest req, HttpServletRequest request) {
        String attemptKey = LoginAttemptGuard.clientIp(request) + "|" + attemptIdentity(req);
        if (!loginAttemptGuard.allow(attemptKey)) {
            return Result.fail(ErrorCode.TOO_MANY_ATTEMPTS);
        }
        LoginService.Authenticated authenticated;
        try {
            authenticated = loginUseCase.authenticate(new LoginService.Command(
                    req == null ? null : req.username(),
                    req == null ? null : req.userId(),
                    req == null ? null : req.password()));
        } catch (BizException e) {
            loginAttemptGuard.recordFailure(attemptKey);
            return Result.fail(e.code());
        }
        loginAttemptGuard.recordSuccess(attemptKey);
        return issueTokens(authenticated);
    }

    @PostMapping("/register")
    public Result<Map<String, Object>> register(@RequestBody RegisterRequest req) {
        UserProfile profile = registerUseCase.register(new RegisterService.Command(
                req == null ? null : req.username(),
                req == null ? null : req.password(),
                req == null ? null : req.nickname(),
                req == null ? null : req.campusId()));
        Actor actor = new Actor(profile.id(), profile.username(), profile.nickname(),
                Set.of(Role.USER), profile.status());
        return issueTokens(new LoginService.Authenticated(actor, Role.USER.name()));
    }

    @PostMapping("/refresh")
    public Result<Map<String, Object>> refresh(@RequestBody RefreshRequest req) {
        if (!(authPort instanceof RefreshTokenProvider refreshTokenPort)) {
            return Result.fail(ErrorCode.UNAUTHORIZED);
        }
        return refreshTokenPort.refresh(req == null ? null : req.refreshToken())
                .map(pair -> {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("token", pair.accessToken());       // 兼容旧前端
                    data.put("accessToken", pair.accessToken());
                    data.put("refreshToken", pair.refreshToken());
                    return Result.ok(data);
                })
                .orElseGet(() -> Result.fail(ErrorCode.UNAUTHORIZED));
    }

    @PostMapping("/logout")
    public Result<Void> logout(@RequestHeader(value = "Authorization", required = false) String auth,
                               @RequestBody(required = false) LogoutRequest req) {
        String accessToken = auth != null && auth.startsWith("Bearer ") ? auth.substring(7).trim() : null;
        boolean validAccess = accessToken != null && authPort.resolve(accessToken).isPresent();
        boolean validRefresh = false;
        if (req != null && authPort instanceof RefreshTokenProvider refreshTokenPort) {
            validRefresh = refreshTokenPort.revokeRefresh(req.refreshToken());
        }
        if (!validAccess && !validRefresh) {
            return Result.fail(ErrorCode.UNAUTHORIZED);
        }
        if (validAccess) {
            authPort.logout(accessToken);
        }
        return Result.ok(null);
    }

    private Result<Map<String, Object>> issueTokens(LoginService.Authenticated authenticated) {
        long userId = authenticated.userId();
        Map<String, Object> data = new LinkedHashMap<>();
        if (authPort instanceof RefreshTokenProvider refreshTokenPort) {
            var pair = refreshTokenPort.loginWithRefresh(userId);
            data.put("token", pair.accessToken());       // 兼容旧前端
            data.put("accessToken", pair.accessToken());
            data.put("refreshToken", pair.refreshToken());
        } else {
            String token = authPort.login(userId);
            data.put("token", token);
            data.put("accessToken", token);
        }
        data.put("userId", userId);
        data.put("username", authenticated.actor().username());
        data.put("displayName", authenticated.actor().nickname());
        data.put("roles", authenticated.roles().stream().map(Role::name).sorted().toList());
        data.put("role", authenticated.legacyRole());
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
