package com.peergrab.web.auth;

import com.peergrab.core.service.identity.AuthSessionService;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.service.identity.UserQueryService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.util.Optional;
import java.util.Set;

/**
 * 认证拦截器：解析 Bearer token 得到当前用户，并补齐账号状态与角色。
 *
 * <p>身份 id 来自 AuthSessionService（Session / JWT）；状态与角色来自 user_directory。
 * 目录实现自带 1s 本地缓存（peergrab.auth.actor-cache-ms），所以每请求的
 * “禁用/改角色”最坏延迟 1 秒，换取鉴权链路不查库。</p>
 *
 * <p>后门开关 peergrab.auth.allow-header-identity：默认 false；
 * 测试/压测 profile 设为 true 时允许 X-User-Id 直传，未知 id 按 USER 处理。</p>
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private final AuthSessionService authTokens;
    private final UserQueryService directory;
    private final boolean allowHeaderIdentity;
    private final Timer acceptedResolve;
    private final Timer rejectedResolve;
    private final Timer failedResolve;

    @Autowired
    public AuthInterceptor(AuthSessionService authTokens,
                           UserQueryService directory,
                           @Value("${peergrab.auth.allow-header-identity:false}") boolean allowHeaderIdentity,
                           MeterRegistry registry) {
        this.authTokens = authTokens;
        this.directory = directory;
        this.allowHeaderIdentity = allowHeaderIdentity;
        this.acceptedResolve = resolveTimer(registry, "accepted");
        this.rejectedResolve = resolveTimer(registry, "rejected");
        this.failedResolve = resolveTimer(registry, "error");
    }

    /** 单测便捷构造：不查用户目录，解析出的 id 一律视为 ACTIVE USER。 */
    AuthInterceptor(AuthSessionService authTokens, boolean allowHeaderIdentity, MeterRegistry registry) {
        this(authTokens, null, allowHeaderIdentity, registry);
    }

    private static Timer resolveTimer(MeterRegistry registry, String outcome) {
        return Timer.builder("peergrab.auth.resolve")
                .description("Bearer authentication resolution, including the session store lookup")
                .tag("outcome", outcome)
                .publishPercentileHistogram()
                .register(registry);
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler) {
        Long userId = null;
        boolean headerIdentity = false;

        // 后门：测试与压测直传 X-User-Id
        if (allowHeaderIdentity) {
            String header = req.getHeader("X-User-Id");
            if (header != null && !header.isBlank()) {
                try {
                    userId = Long.parseLong(header);
                    headerIdentity = true;
                } catch (NumberFormatException ignored) {
                    // 无效头忽略，继续走 token 路径
                }
            }
        }

        // 正门：Bearer token
        if (userId == null) {
            String auth = req.getHeader("Authorization");
            if (auth != null && auth.startsWith("Bearer ")) {
                long started = System.nanoTime();
                Timer timer = failedResolve;
                try {
                    Optional<Long> resolved = authTokens.resolve(auth.substring(7).trim());
                    userId = resolved.orElse(null);
                    timer = userId == null ? rejectedResolve : acceptedResolve;
                } finally {
                    timer.record(System.nanoTime() - started, java.util.concurrent.TimeUnit.NANOSECONDS);
                }
            }
        }

        if (userId == null) {
            resp.setStatus(401);
            return false;
        }

        UserProfile profile = directory == null ? null : directory.findById(userId).orElse(null);
        // 目录里不存在的 Bearer 用户（例如账号删除后会话仍存活）必须拒绝；
        // X-User-Id 测试后门沿用历史行为，允许合成身份。
        if (directory != null && profile == null && !headerIdentity) {
            resp.setStatus(401);
            return false;
        }
        if (profile != null && !profile.active()) {
            rejectDisabled(resp);
            return false;
        }
        Set<Role> roles = profile == null || directory == null
                ? Set.of(Role.USER) : directory.rolesOf(userId);
        if (roles == null || roles.isEmpty()) {
            roles = Set.of(Role.USER);
        }

        req.setAttribute(CurrentUser.ATTR, userId);
        req.setAttribute(CurrentUser.ATTR_ROLES, roles);
        return true;
    }

    private static void rejectDisabled(HttpServletResponse resp) {
        resp.setStatus(403);
        resp.setContentType("application/json;charset=UTF-8");
        try {
            resp.getWriter().write("{\"code\":\"USER_DISABLED\",\"message\":\"账号已被禁用\",\"data\":null}");
        } catch (IOException ignored) {
            // 响应流已关闭时只保留状态码。
        }
    }
}
