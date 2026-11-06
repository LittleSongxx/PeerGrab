package com.peergrab.presentation.auth;

import com.peergrab.domain.auth.ports.AuthPort;
import com.peergrab.domain.auth.ports.RefreshTokenPort;
import com.peergrab.domain.identity.model.Actor;
import com.peergrab.domain.identity.model.Role;
import com.peergrab.domain.identity.model.UserProfile;
import com.peergrab.application.usecase.identity.LoginUseCase;
import com.peergrab.application.usecase.identity.RegisterUseCase;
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

    private final AuthPort authPort;
    private final LoginUseCase loginUseCase;
    private final RegisterUseCase registerUseCase;
    private final LoginAttemptGuard loginAttemptGuard;

    @Autowired
    public AuthController(AuthPort authPort,
                          LoginUseCase loginUseCase,
                          RegisterUseCase registerUseCase,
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
        LoginUseCase.Authenticated authenticated;
        try {
            authenticated = loginUseCase.authenticate(new LoginUseCase.Command(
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
        UserProfile profile = registerUseCase.register(new RegisterUseCase.Command(
                req == null ? null : req.username(),
                req == null ? null : req.password(),
                req == null ? null : req.nickname(),
                req == null ? null : req.campusId()));
        Actor actor = new Actor(profile.id(), profile.username(), profile.nickname(),
                Set.of(Role.USER), profile.status());
        return issueTokens(new LoginUseCase.Authenticated(actor, Role.USER.name()));
    }

    @PostMapping("/refresh")
    public Result<Map<String, Object>> refresh(@RequestBody RefreshRequest req) {
        if (!(authPort instanceof RefreshTokenPort refreshTokenPort)) {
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
        if (req != null && authPort instanceof RefreshTokenPort refreshTokenPort) {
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

    private Result<Map<String, Object>> issueTokens(LoginUseCase.Authenticated authenticated) {
        long userId = authenticated.userId();
        Map<String, Object> data = new LinkedHashMap<>();
        if (authPort instanceof RefreshTokenPort refreshTokenPort) {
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
