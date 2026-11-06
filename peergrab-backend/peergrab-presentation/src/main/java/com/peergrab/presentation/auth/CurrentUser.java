package com.peergrab.presentation.auth;

import com.peergrab.domain.identity.model.Role;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.Set;

/**
 * 当前请求者的用户 id 与角色。由 AuthInterceptor 解析 token 后放进 request attribute，
 * Controller 通过本类静态方法获取——比每个方法都传一遍参数干净。
 */
public final class CurrentUser {

    public static final String ATTR = "currentUserId";
    public static final String ATTR_ROLES = "currentUserRoles";

    private CurrentUser() {
    }

    public static long get() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        Object v = attrs == null ? null : attrs.getAttribute(ATTR, RequestAttributes.SCOPE_REQUEST);
        if (v == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "未登录或会话已过期");
        }
        return (Long) v;
    }

    /** 当前请求者角色；未解析到角色时按最小权限 USER 处理。 */
    @SuppressWarnings("unchecked")
    public static Set<Role> roles() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        Object v = attrs == null ? null : attrs.getAttribute(ATTR_ROLES, RequestAttributes.SCOPE_REQUEST);
        if (v instanceof Set<?> roles) {
            return (Set<Role>) roles;
        }
        return Set.of(Role.USER);
    }

    public static boolean hasRole(Role role) {
        return role != null && roles().contains(role);
    }

    public static boolean isAdmin() {
        return hasRole(Role.ADMIN);
    }

    public static boolean isArbitrator() {
        return hasRole(Role.ARBITRATOR);
    }
}
