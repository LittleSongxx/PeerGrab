package com.peergrab.web.auth;

import com.peergrab.core.model.identity.Credential;
import com.peergrab.shared.BizException;

import com.peergrab.core.service.identity.LoginService;
import com.peergrab.core.service.identity.AuthSessionService;
import com.peergrab.core.service.identity.RegisterService;
import com.peergrab.core.integration.auth.RefreshTokenProvider;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.repository.identity.CredentialRepository;
import com.peergrab.core.integration.auth.PasswordHasher;
import com.peergrab.core.repository.identity.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 登录/注册/刷新/登出控制器单测：不启动 Spring，用内存端口替身验证
 * “BCrypt 凭证真值 + 角色数组 + refresh 轮换”的行为契约。
 */
class AuthControllerTest {

    private final FakeAuthPort authTokens = new FakeAuthPort();
    private final InMemoryIdentity identity = new InMemoryIdentity();
    private final LoginService loginService = new LoginService(identity, identity, identity);
    private final RegisterService registerService = new RegisterService(identity, identity, identity,
            org.springframework.transaction.support.TransactionOperations.withoutTransaction(), 4);
    private final AuthController controller = new AuthController(new AuthSessionService(authTokens), loginService,
            registerService, new LoginAttemptGuard(false, 5, 60, 300));

    @Test
    @DisplayName("按用户名或 userId 登录均返回 roles[] 与兼容字段 role")
    void login_returns_roles_and_legacy_role() {
        var byName = controller.login(new AuthController.LoginRequest(null, "publisher1001", "publisher-password"));
        assertEquals("OK", byName.code());
        Map<String, Object> data = byName.data();
        assertEquals(data.get("token"), data.get("accessToken"));
        assertNotEquals("null", String.valueOf(data.get("refreshToken")));
        assertEquals(1001L, data.get("userId"));
        assertEquals(List.of("USER"), data.get("roles"));
        assertEquals("USER", data.get("role"));

        var admin = controller.login(new AuthController.LoginRequest(9002L, null, "admin-password"));
        assertEquals("OK", admin.code());
        assertEquals(List.of("ADMIN"), admin.data().get("roles"));
        assertEquals("ADMIN", admin.data().get("role"));

        var arbitrator = controller.login(new AuthController.LoginRequest(null, "arbitrator9001", "arbitrator-password"));
        assertEquals("OK", arbitrator.code());
        assertEquals("ARBITRATOR", arbitrator.data().get("role"));
    }

    @Test
    @DisplayName("错误口令 / 未知用户 / 已禁用账号都被拒绝，禁用返回 USER_DISABLED")
    void login_rejects_bad_credentials_and_disabled() {
        assertEquals("INVALID_CREDENTIALS", controller.login(
                new AuthController.LoginRequest(1001L, null, "wrong-password")).code());
        assertEquals("INVALID_CREDENTIALS", controller.login(
                new AuthController.LoginRequest(null, "nobody", "whatever123")).code());
        assertEquals("INVALID_CREDENTIALS", controller.login(
                new AuthController.LoginRequest(1001L, null, null)).code());
        assertEquals("USER_DISABLED", controller.login(
                new AuthController.LoginRequest(1003L, null, "disabled-password")).code());
    }

    @Test
    @DisplayName("注册成功即签发 token；重复用户名与弱口令被拒")
    void register_creates_user_and_issues_tokens() {
        var registered = controller.register(new AuthController.RegisterRequest(
                "new_student", "password123", "新同学", 1L));
        assertEquals("OK", registered.code());
        assertEquals(List.of("USER"), registered.data().get("roles"));
        assertEquals("new_student", registered.data().get("username"));
        assertNotNull(registered.data().get("accessToken"));

        var duplicate = assertThrows(com.peergrab.shared.BizException.class,
                () -> controller.register(new AuthController.RegisterRequest(
                        "new_student", "password456", "重复", 1L)));
        assertEquals("USERNAME_TAKEN", duplicate.code().name());
        var weak = assertThrows(com.peergrab.shared.BizException.class,
                () -> controller.register(new AuthController.RegisterRequest(
                        "short_pwd", "123", "弱口令", 1L)));
        assertEquals("INVALID_ARGUMENT", weak.code().name());
        var badName = assertThrows(com.peergrab.shared.BizException.class,
                () -> controller.register(new AuthController.RegisterRequest(
                        "bad name", "password123", "非法用户名", 1L)));
        assertEquals("INVALID_ARGUMENT", badName.code().name());

        var login = controller.login(new AuthController.LoginRequest(null, "new_student", "password123"));
        assertEquals("OK", login.code());
    }

    @Test
    @DisplayName("JWT refresh token 刷新后轮换，旧 token 复用被拒绝")
    void refresh_rotates_token_and_rejects_replay() {
        var login = controller.login(new AuthController.LoginRequest(1001L, null, "publisher-password")).data();
        String refreshToken = String.valueOf(login.get("refreshToken"));

        var refreshed = controller.refresh(new AuthController.RefreshRequest(refreshToken));
        assertEquals("OK", refreshed.code());
        String nextRefreshToken = String.valueOf(refreshed.data().get("refreshToken"));
        assertNotEquals(refreshToken, nextRefreshToken);

        assertEquals("UNAUTHORIZED",
                controller.refresh(new AuthController.RefreshRequest(refreshToken)).code());
    }

    @Test
    @DisplayName("登出时吊销 refresh token；access 失效后可用 refresh 登出")
    void logout_revokes_refresh_token() {
        var login = controller.login(new AuthController.LoginRequest(1001L, null, "publisher-password")).data();
        String refreshToken = String.valueOf(login.get("refreshToken"));

        assertEquals("UNAUTHORIZED", controller.logout(null, null).code());
        assertEquals("OK", controller.logout(null, new AuthController.LogoutRequest(refreshToken)).code());
        assertEquals("UNAUTHORIZED",
                controller.refresh(new AuthController.RefreshRequest(refreshToken)).code());
    }

    // ---------------------------------------------------------------- fakes

    private static final class InMemoryIdentity
            implements UserRepository, CredentialRepository, PasswordHasher {

        private final Map<Long, UserProfile> users = new LinkedHashMap<>();
        private final Map<Long, Set<Role>> roles = new HashMap<>();
        private final Map<Long, String> hashes = new HashMap<>();
        private int sequence = 5000;

        InMemoryIdentity() {
            add(1001L, "publisher1001", "发单同学", UserProfile.Status.ACTIVE,
                    Set.of(Role.USER), "publisher-password");
            add(2001L, "runner2001", "跑腿同学 2001", UserProfile.Status.ACTIVE,
                    Set.of(Role.USER), "runner-password");
            add(1003L, "disabled1003", "禁用同学", UserProfile.Status.DISABLED,
                    Set.of(Role.USER), "disabled-password");
            add(9001L, "arbitrator9001", "仲裁员", UserProfile.Status.ACTIVE,
                    Set.of(Role.ARBITRATOR), "arbitrator-password");
            add(9002L, "admin9002", "管理员", UserProfile.Status.ACTIVE,
                    Set.of(Role.ADMIN), "admin-password");
        }

        private void add(long id, String username, String nickname, UserProfile.Status status,
                         Set<Role> userRoles, String rawPassword) {
            users.put(id, new UserProfile(id, username, nickname, 1L, status,
                    BigDecimal.ZERO, 0, Instant.now()));
            roles.put(id, userRoles);
            hashes.put(id, hash(rawPassword));
        }

        @Override
        public Optional<UserProfile> findById(long userId) {
            return Optional.ofNullable(users.get(userId));
        }

        @Override
        public Optional<UserProfile> findByUsername(String username) {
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
        public Optional<com.peergrab.core.model.identity.Credential> find(long userId) {
            String hash = hashes.get(userId);
            return hash == null ? Optional.empty()
                    : Optional.of(new com.peergrab.core.model.identity.Credential(userId, hash));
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

    private static final class FakeAuthPort implements RefreshTokenProvider {

        private final Map<String, Long> refreshTokens = new HashMap<>();
        private int accessSequence;
        private int refreshSequence;

        @Override
        public TokenPair loginWithRefresh(long userId) {
            return new TokenPair(issueAccess(userId), issueRefresh(userId), userId);
        }

        @Override
        public Optional<TokenPair> refresh(String refreshToken) {
            Long userId = refreshTokens.remove(refreshToken);
            if (userId == null) {
                return Optional.empty();
            }
            return Optional.of(new TokenPair(issueAccess(userId), issueRefresh(userId), userId));
        }

        @Override
        public boolean revokeRefresh(String refreshToken) {
            return refreshTokens.remove(refreshToken) != null;
        }

        @Override
        public String login(long userId) {
            return issueAccess(userId);
        }

        @Override
        public Optional<Long> resolve(String token) {
            return Optional.empty();
        }

        @Override
        public void logout(String token) {
        }

        private String issueAccess(long userId) {
            return "access-" + userId + "-" + (++accessSequence);
        }

        private String issueRefresh(long userId) {
            String token = "refresh-" + userId + "-" + (++refreshSequence);
            refreshTokens.put(token, userId);
            return token;
        }
    }
}
