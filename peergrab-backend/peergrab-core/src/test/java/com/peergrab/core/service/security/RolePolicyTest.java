package com.peergrab.core.service.security;

import com.peergrab.core.model.identity.StudentVerification;

import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.repository.identity.StudentVerificationRepository;
import com.peergrab.core.repository.identity.UserRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** RBAC 策略与“学生认证抢单阀门”单测。 */
class RolePolicyTest {

    private final FakeDirectory directory = new FakeDirectory();
    private final ActorRolePolicy policy = new ActorRolePolicy(directory);

    @Test
    @DisplayName("只允许纯 USER 角色交易；管理员/仲裁员被 requireTradable 拒绝")
    void tradable_only_for_user_role() {
        assertTrue(policy.isTradable(1001L));
        assertFalse(policy.isTradable(9001L));
        assertFalse(policy.isTradable(9002L));

        assertEquals(ErrorCode.ROLE_NOT_ALLOWED, assertThrows(BizException.class,
                () -> policy.requireTradable(9001L)).code());
        assertEquals(ErrorCode.ROLE_NOT_ALLOWED, assertThrows(BizException.class,
                () -> policy.requireTradable(9002L)).code());
        assertDoesNotThrow(() -> policy.requireTradable(1001L));
    }

    @Test
    @DisplayName("管理员/仲裁员动作按角色集合判定")
    void admin_and_arbitrator_guards() {
        assertTrue(policy.isAdmin(9002L));
        assertTrue(policy.isArbitrator(9001L));
        assertEquals(ErrorCode.ADMIN_ONLY, assertThrows(BizException.class,
                () -> policy.requireAdmin(1001L)).code());
        assertDoesNotThrow(() -> policy.requireAdmin(9002L));
        assertEquals(ErrorCode.UNAUTHORIZED, assertThrows(BizException.class,
                () -> policy.requireArbitrator(1001L)).code());
        assertDoesNotThrow(() -> policy.requireArbitrator(9001L));
    }

    @Test
    @DisplayName("旧单测兼容构造：固定 id 视为 ARBITRATOR，其余视为 USER")
    void legacy_constructor_maps_fixed_arbitrator() {
        @SuppressWarnings("deprecation")
        ActorRolePolicy legacy = new ActorRolePolicy(9001L);
        assertTrue(legacy.isArbitrator(9001L));
        assertFalse(legacy.isArbitrator(1001L));
        assertTrue(legacy.isTradable(1001L));
        assertEquals(ErrorCode.ADMIN_ONLY, assertThrows(BizException.class,
                () -> legacy.requireAdmin(9002L)).code());
    }

    @Test
    @DisplayName("学生认证阀门：注册用户未通过则拒绝；未注册的历史身份放行；可用开关关闭")
    void student_verification_policy() {
        FakeVerifications verifications = new FakeVerifications();
        verifications.approved.add(2002L);
        StudentVerificationPolicy enforcing = new StudentVerificationPolicy(
                true, directory, verifications);

        assertFalse(enforcing.isEligible(2001L), "2001 在目录中但未认证");
        assertTrue(enforcing.isEligible(2002L), "2002 已认证");
        assertTrue(enforcing.isEligible(3001L), "未注册历史/压测身份放行");
        assertEquals(ErrorCode.STUDENT_NOT_VERIFIED, assertThrows(BizException.class,
                () -> enforcing.requireEligible(2001L)).code());

        StudentVerificationPolicy disabled = new StudentVerificationPolicy(false, directory, verifications);
        assertTrue(disabled.isEligible(2001L));
        assertTrue(StudentVerificationPolicy.allowAll().isEligible(2001L));
    }

    // ---------------------------------------------------------------- fakes

    private static final class FakeDirectory implements UserRepository {

        private final Map<Long, Set<Role>> roles = Map.of(
                1001L, Set.of(Role.USER),
                2001L, Set.of(Role.USER),
                2002L, Set.of(Role.USER),
                9001L, Set.of(Role.ARBITRATOR),
                9002L, Set.of(Role.ADMIN));

        @Override
        public Optional<UserProfile> findById(long userId) {
            return roles.containsKey(userId)
                    ? Optional.of(new UserProfile(userId, "user" + userId, "同学", 1L,
                    UserProfile.Status.ACTIVE, BigDecimal.ZERO, 0, Instant.now()))
                    : Optional.empty();
        }

        @Override
        public Optional<UserProfile> findByUsername(String username) {
            return Optional.empty();
        }

        @Override
        public boolean exists(long userId) {
            return roles.containsKey(userId);
        }

        @Override
        public Set<Role> rolesOf(long userId) {
            return roles.getOrDefault(userId, Set.of());
        }

        @Override
        public UserProfile register(String username, String nickname, long campusId) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class FakeVerifications implements StudentVerificationRepository {

        private final Set<Long> approved = new java.util.HashSet<>();

        @Override
        public Optional<com.peergrab.core.model.identity.StudentVerification> findByUserId(long userId) {
            return Optional.empty();
        }

        @Override
        public Optional<com.peergrab.core.model.identity.StudentVerification> findById(long id) {
            return Optional.empty();
        }

        @Override
        public boolean isApproved(long userId) {
            return approved.contains(userId);
        }

        @Override
        public long submit(com.peergrab.core.model.identity.StudentVerification submission) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.List<com.peergrab.core.model.identity.StudentVerification> listByStatus(
                com.peergrab.core.model.identity.StudentVerification.Status status, int offset, int limit) {
            return java.util.List.of();
        }

        @Override
        public int review(long id, long reviewerId,
                          com.peergrab.core.model.identity.StudentVerification.Status target,
                          String comment) {
            return 0;
        }
    }
}
