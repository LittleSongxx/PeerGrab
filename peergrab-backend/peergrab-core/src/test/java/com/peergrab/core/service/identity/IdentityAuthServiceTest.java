package com.peergrab.core.service.identity;

import com.peergrab.core.model.identity.Credential;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.repository.identity.CredentialRepository;
import com.peergrab.core.integration.auth.PasswordHasher;
import com.peergrab.core.repository.identity.UserRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 登录/注册用例单测：凭证真值、禁用账号、用户名唯一与口令强度。 */
class IdentityAuthServiceTest {

    private final FakeIdentity identity = new FakeIdentity();
    private final LoginService login = new LoginService(identity, identity, identity);
    private final RegisterService register = new RegisterService(identity, identity, identity,
            org.springframework.transaction.support.TransactionOperations.withoutTransaction(), 4);

    @Test
    @DisplayName("用户名或 userId 登录成功，返回角色与 BCrypt 校验结果")
    void login_by_username_or_user_id() {
        var byName = login.authenticate(new LoginService.Command("runner2001", null, "runner-password"));
        assertEquals(2001L, byName.userId());
        assertEquals(Set.of(Role.USER), byName.roles());
        assertEquals("USER", byName.legacyRole());

        var byId = login.authenticate(new LoginService.Command(null, 9002L, "admin-password"));
        assertEquals(Set.of(Role.ADMIN), byId.roles());
        assertEquals("ADMIN", byId.legacyRole());
    }

    @Test
    @DisplayName("错误口令、未知用户、禁用账号分别返回 INVALID_CREDENTIALS / USER_DISABLED")
    void login_rejects_bad_credentials() {
        assertEquals(ErrorCode.INVALID_CREDENTIALS, assertThrows(BizException.class,
                () -> login.authenticate(new LoginService.Command("runner2001", null, "wrong-password"))).code());
        assertEquals(ErrorCode.INVALID_CREDENTIALS, assertThrows(BizException.class,
                () -> login.authenticate(new LoginService.Command("nobody", null, "whatever123"))).code());
        assertEquals(ErrorCode.INVALID_CREDENTIALS, assertThrows(BizException.class,
                () -> login.authenticate(new LoginService.Command(null, null, "whatever123"))).code());
        assertEquals(ErrorCode.USER_DISABLED, assertThrows(BizException.class,
                () -> login.authenticate(new LoginService.Command(null, 1003L, "disabled-password"))).code());
    }

    @Test
    @DisplayName("注册写入 BCrypt 哈希并授予 USER 角色；重复用户名/弱口令被拒")
    void register_validates_username_and_password() {
        UserProfile profile = register.register(new RegisterService.Command(
                "student_a", "password123", null, 1L));
        assertEquals("student_a", profile.username());
        assertEquals("同学student_a", profile.nickname());
        assertEquals(Set.of(Role.USER), identity.rolesOf(profile.id()));
        assertTrue(identity.hashes.get(profile.id()).startsWith("enc:"));

        assertEquals(ErrorCode.USERNAME_TAKEN, assertThrows(BizException.class,
                () -> register.register(new RegisterService.Command("student_a", "password456", null, 1L))).code());
        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(BizException.class,
                () -> register.register(new RegisterService.Command("student_b", "short", null, 1L))).code());
        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(BizException.class,
                () -> register.register(new RegisterService.Command("bad name", "password123", null, 1L))).code());
    }

    private static final class FakeIdentity implements UserRepository, CredentialRepository, PasswordHasher {

        private final Map<Long, UserProfile> users = new LinkedHashMap<>();
        private final Map<Long, Set<Role>> roles = new HashMap<>();
        private final Map<Long, String> hashes = new HashMap<>();
        private int sequence = 7000;

        FakeIdentity() {
            add(1001L, "publisher1001", "发单同学", UserProfile.Status.ACTIVE,
                    Set.of(Role.USER), "publisher-password");
            add(2001L, "runner2001", "跑腿同学", UserProfile.Status.ACTIVE,
                    Set.of(Role.USER), "runner-password");
            add(1003L, "disabled1003", "禁用同学", UserProfile.Status.DISABLED,
                    Set.of(Role.USER), "disabled-password");
            add(9002L, "admin9002", "管理员", UserProfile.Status.ACTIVE,
                    Set.of(Role.ADMIN), "admin-password");
        }

        private void add(long id, String username, String nickname, UserProfile.Status status,
                         Set<Role> userRoles, String rawPassword) {
            users.put(id, new UserProfile(id, username, nickname, 1L, status,
                    BigDecimal.ZERO, 0, Instant.now()));
            roles.put(id, userRoles);
            hashes.put(id, "enc:" + rawPassword);
        }

        @Override
        public Optional<UserProfile> findById(long userId) {
            return Optional.ofNullable(users.get(userId));
        }

        @Override
        public Optional<UserProfile> findByUsername(String username) {
            if (username == null) {
                return Optional.empty();
            }
            return users.values().stream()
                    .filter(user -> user.username().equals(username))
                    .findFirst();
        }

        @Override
        public boolean exists(long userId) {
            return users.containsKey(userId);
        }

        @Override
        public Set<Role> rolesOf(long userId) {
            return roles.getOrDefault(userId, Set.of());
        }

        @Override
        public UserProfile register(String username, String nickname, long campusId) {
            long userId = ++sequence;
            UserProfile profile = new UserProfile(userId, username, nickname, campusId,
                    UserProfile.Status.ACTIVE, BigDecimal.ZERO, 0, Instant.now());
            users.put(userId, profile);
            roles.put(userId, Set.of(Role.USER));
            return profile;
        }

        @Override
        public Optional<Credential> find(long userId) {
            String hash = hashes.get(userId);
            return hash == null ? Optional.empty() : Optional.of(new Credential(userId, hash));
        }

        @Override
        public void upsert(long userId, String passwordHash) {
            hashes.put(userId, passwordHash);
        }

        @Override
        public String hash(String rawPassword) {
            return "enc:" + rawPassword;
        }

        @Override
        public boolean matches(String rawPassword, String passwordHash) {
            return rawPassword != null && passwordHash != null
                    && passwordHash.equals("enc:" + rawPassword);
        }
    }
}
