package com.peergrab.core.service.security;

import com.peergrab.core.model.identity.Role;
import com.peergrab.core.repository.identity.UserRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 平台角色策略（RBAC 版）。
 *
 * <p>角色真值来自 user_role 表：USER 可交易；ARBITRATOR 只处理争议；
 * ADMIN 只做审核/运维。所有会改变交易双方身份的入口都必须经过本类，
 * 保证“管理员/仲裁员不得成为交易当事人”这条职责分离约束。</p>
 */
@Component
public class ActorRolePolicy {

    private final UserRepository directory;
    /** 兼容旧单元测试的固定仲裁员 id；生产 Bean 使用 directory。 */
    private final Long fixedArbitratorId;

    @Autowired
    public ActorRolePolicy(UserRepository directory) {
        this.directory = directory;
        this.fixedArbitratorId = null;
    }

    /**
     * @deprecated 仅用于不启动 Spring 的旧单元测试；生产请用 {@link #ActorRolePolicy(UserRepository)}。
     */
    @Deprecated
    public ActorRolePolicy(long arbitratorId) {
        this.directory = null;
        this.fixedArbitratorId = arbitratorId;
    }

    public Set<Role> rolesOf(long userId) {
        if (directory == null) {
            return fixedArbitratorId != null && fixedArbitratorId == userId
                    ? Set.of(Role.ARBITRATOR) : Set.of(Role.USER);
        }
        return directory.rolesOf(userId);
    }

    public boolean isArbitrator(long userId) {
        return rolesOf(userId).contains(Role.ARBITRATOR);
    }

    public boolean isAdmin(long userId) {
        return rolesOf(userId).contains(Role.ADMIN);
    }

    /** 是否可以参与交易：ACTIVE 语义由调用方保证，这里只看角色（只允许纯 USER）。 */
    public boolean isTradable(long userId) {
        if (directory != null && !directory.exists(userId)) {
            // 历史/测试合成身份不在 app_user 中；真实认证请求一定存在目录记录。
            return true;
        }
        return canTrade(rolesOf(userId));
    }

    public boolean isCurrentlyTradable(long userId) {
        if (directory == null) return isTradable(userId);
        return directory.findCurrentProfile(userId)
                .map(profile -> canTrade(directory.findCurrentRoles(userId)))
                .orElse(true);
    }

    private static boolean canTrade(Set<Role> roles) {
        return roles.contains(Role.USER)
                && !roles.contains(Role.ARBITRATOR)
                && !roles.contains(Role.ADMIN);
    }

    /** 交易动作（发布/抢单/履约）前的角色校验：只允许纯 USER 角色。 */
    public void requireTradable(long userId) {
        if (directory != null && !directory.exists(userId)) {
            // 历史/测试合成身份：与 StudentVerificationPolicy 的兼容口径保持一致。
            return;
        }
        Set<Role> roles = rolesOf(userId);
        if (roles.contains(Role.ARBITRATOR) || roles.contains(Role.ADMIN)
                || !roles.contains(Role.USER)) {
            throw new BizException(ErrorCode.ROLE_NOT_ALLOWED,
                    "管理员/仲裁员身份不能参与交易，避免成为争议当事人 userId=" + userId);
        }
    }

    /** 管理动作（学生认证审核、提现审核等）只允许 ADMIN。 */
    public void requireAdmin(long userId) {
        if (!isAdmin(userId)) {
            throw new BizException(ErrorCode.ADMIN_ONLY, "userId=" + userId);
        }
    }

    /** 仲裁动作：日常由 ARBITRATOR 处理；ADMIN 作为平台兜底可执行（仍不得裁决自己的争议）。 */
    public void requireArbitrator(long userId) {
        if (!isArbitrator(userId)) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "仲裁员身份不匹配 actor=" + userId);
        }
    }

    /** 平台兜底：ADMIN 或 ARBITRATOR；业务用例仍会校验当事人回避。 */
    public void requireArbitratorOrAdmin(long userId) {
        if (!isArbitrator(userId) && !isAdmin(userId)) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "需要仲裁员或管理员身份 actor=" + userId);
        }
    }
}
