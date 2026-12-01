package com.peergrab.core.service.query;

import java.time.Instant;

import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.identity.Role;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 计算"当前请求者对这个任务能做什么"（availableActions）。
 *
 * ── 为什么要这个东西 ──
 * 状态机（ErrandStatus.allowedTargets + 模型方法里的身份校验）是本项目核心资产。
 * 如果前端按"status === 'DELIVERED' && isPublisher"自己渲染按钮，
 * 就是状态机的第二份副本——状态一改、前端漏改，两边必然漂移。
 * 所以前端只负责"后端给了哪个 action 就渲染哪个按钮"，判断逻辑集中在这里。
 *
 * ── 如何不产生第二份状态机 ──
 * 本类不重写"哪些状态能流转"，而是复用业务模型的 allowedTargets() 做候选过滤，
 * 只在其上叠加"谁有资格"的角色/身份判断。流转规则变了，这里自动跟着变。
 */
@Component
public class ErrandActionResolver {

    /** 兼容旧单测的固定仲裁员 id；生产 Bean 不设置它。 */
    private final Long fixedArbitratorId;

    @org.springframework.beans.factory.annotation.Autowired
    public ErrandActionResolver() {
        this.fixedArbitratorId = null;
    }

    /**
     * @deprecated 仅用于不启动 Spring 的旧单元测试；新代码请传 viewer 的角色集合。
     */
    @Deprecated
    public ErrandActionResolver(long arbitratorId) {
        this.fixedArbitratorId = arbitratorId;
    }

    public record Resolved(List<String> actions, String role) {
    }

    public Resolved resolve(Errand errand, long viewerId, Set<Role> roles) {
        return resolve(errand.status(), errand.publisherId(), errand.grabberId(), viewerId, roles,
                errand.confirmDeadlineAt());
    }

    /** Cached detail carries these fields, so action resolution needs no extra DB read. */
    public Resolved resolve(ErrandStatus status, long publisherId, Long grabberId,
                            long viewerId, Set<Role> roles) {
        return resolve(status, publisherId, grabberId, viewerId, roles, null);
    }

    public Resolved resolve(ErrandStatus status, long publisherId, Long grabberId,
                            long viewerId, Set<Role> roles, Instant confirmDeadlineAt) {
        Set<Role> safeRoles = roles == null ? Set.of() : roles;
        List<String> actions = new ArrayList<>();

        boolean isPublisher = publisherId == viewerId;
        boolean isCurrentRunner = grabberId != null && grabberId == viewerId;
        boolean isArbitrator = safeRoles.contains(Role.ARBITRATOR);
        boolean isAdmin = safeRoles.contains(Role.ADMIN);
        boolean tradable = safeRoles.contains(Role.USER) && !isArbitrator && !isAdmin;

        // 抢单：纯 USER 角色、非发单人；管理员/仲裁员不参与交易（避免自裁）。
        if (status.grabbable() && !isPublisher && tradable) {
            actions.add("GRAB");
        }
        if (status == ErrandStatus.LOCKED && isCurrentRunner
                && (confirmDeadlineAt == null || confirmDeadlineAt.isAfter(Instant.now()))) {
            actions.add("CONFIRM");
        }
        if (status == ErrandStatus.ACCEPTED && isCurrentRunner) {
            actions.add("PICKUP");
        }
        if (status == ErrandStatus.PICKED_UP && isCurrentRunner) {
            actions.add("DELIVER");
        }
        // 确认完成：只有发单人（自动结算由系统触发，不是用户动作）
        if (status == ErrandStatus.DELIVERED && isPublisher
                && status.canTransitTo(ErrandStatus.SETTLED)) {
            actions.add("SETTLE");
        }
        // 取消：发单人，仅限没人接单的早期状态。
        if (isPublisher && (status == ErrandStatus.DRAFT || status == ErrandStatus.PUBLISHED)) {
            actions.add("CANCEL");
        }
        // 争议：双方均可，状态机允许争议流转时
        if (isPublisher || isCurrentRunner) {
            if (status.canTransitTo(ErrandStatus.DISPUTED)) {
                actions.add("DISPUTE");
            }
        }
        // 仲裁：只有仲裁员，仅在 DISPUTED
        if (isArbitrator && status == ErrandStatus.DISPUTED) {
            actions.add("ARBITRATE");
        }
        // 评价：终态且是这笔交易的当事人（发单人 / 当前或历史抢中者）。
        if ((status == ErrandStatus.SETTLED || status == ErrandStatus.REFUNDED)
                && (isPublisher || isCurrentRunner)) {
            actions.add("REVIEW");
        }

        String role = isArbitrator ? "ARBITRATOR"
                : isAdmin ? "ADMIN"
                : isPublisher ? "PUBLISHER"
                : isCurrentRunner ? "CURRENT_RUNNER"
                : "VIEWER";
        return new Resolved(actions, role);
    }

    // ---------------------------------------------------------------- legacy

    /**
     * @deprecated 旧接口：没有角色上下文，只能按固定仲裁员 id 推断。请改用带 roles 的重载。
     */
    @Deprecated
    public Resolved resolve(Errand errand, long viewerId) {
        return resolve(errand.status(), errand.publisherId(), errand.grabberId(), viewerId,
                legacyRoles(viewerId));
    }

    /**
     * @deprecated 旧接口：没有角色上下文，只能按固定仲裁员 id 推断。请改用带 roles 的重载。
     */
    @Deprecated
    public Resolved resolve(ErrandStatus status, long publisherId, Long grabberId, long viewerId) {
        return resolve(status, publisherId, grabberId, viewerId, legacyRoles(viewerId));
    }

    private Set<Role> legacyRoles(long viewerId) {
        return fixedArbitratorId != null && fixedArbitratorId == viewerId
                ? Set.of(Role.ARBITRATOR) : Set.of(Role.USER);
    }
}
