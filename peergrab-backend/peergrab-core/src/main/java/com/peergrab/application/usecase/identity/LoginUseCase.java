package com.peergrab.application.usecase.identity;

import com.peergrab.domain.identity.model.Actor;
import com.peergrab.domain.identity.model.Credential;
import com.peergrab.domain.identity.model.Role;
import com.peergrab.domain.identity.model.UserProfile;
import com.peergrab.domain.identity.ports.CredentialPort;
import com.peergrab.domain.identity.ports.PasswordHasherPort;
import com.peergrab.domain.identity.ports.UserDirectoryPort;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 登录用例：用户名或 userId + 密码，校验 BCrypt 哈希与账号状态，返回角色快照。
 *
 * <p>登录入口不再信任“固定演示口令”，身份真值全部来自 app_user / user_credential；
 * 发放 token 属于认证端口职责，由 presentation 层在成功后调用 AuthPort。</p>
 */
@Service
public class LoginUseCase {

    private final UserDirectoryPort directory;
    private final CredentialPort credentials;
    private final PasswordHasherPort hasher;

    public LoginUseCase(UserDirectoryPort directory,
                        CredentialPort credentials,
                        PasswordHasherPort hasher) {
        this.directory = directory;
        this.credentials = credentials;
        this.hasher = hasher;
    }

    public record Command(String username, Long userId, String password) {
    }

    public record Authenticated(Actor actor, String legacyRole) {

        public long userId() {
            return actor.userId();
        }

        public Set<Role> roles() {
            return actor.roles();
        }
    }

    public Authenticated authenticate(Command cmd) {
        if (cmd == null || cmd.password() == null || cmd.password().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_CREDENTIALS, "缺少用户名或密码");
        }
        UserProfile profile = resolveProfile(cmd);
        if (profile == null) {
            throw new BizException(ErrorCode.INVALID_CREDENTIALS, "用户名或密码错误");
        }
        if (!profile.active()) {
            throw new BizException(ErrorCode.USER_DISABLED, "userId=" + profile.id());
        }
        String hash = credentials.find(profile.id())
                .map(Credential::passwordHash)
                .orElse(null);
        if (hash == null || !hasher.matches(cmd.password(), hash)) {
            throw new BizException(ErrorCode.INVALID_CREDENTIALS, "用户名或密码错误");
        }
        Set<Role> roles = directory.rolesOf(profile.id());
        if (roles.isEmpty()) {
            roles = Set.of(Role.USER);
        }
        Actor actor = new Actor(profile.id(), profile.username(), profile.nickname(),
                roles, profile.status());
        return new Authenticated(actor, legacyRole(roles));
    }

    /** 兼容单角色前端：ADMIN > ARBITRATOR > USER 的展示优先级。 */
    public static String legacyRole(Set<Role> roles) {
        if (roles == null || roles.isEmpty()) {
            return Role.USER.name();
        }
        List<Role> ordered = roles.stream()
                .sorted(Comparator.comparingInt(LoginUseCase::rolePriority))
                .toList();
        return ordered.get(0).name();
    }

    private static int rolePriority(Role role) {
        return switch (role) {
            case ADMIN -> 0;
            case ARBITRATOR -> 1;
            case USER -> 2;
        };
    }

    private UserProfile resolveProfile(Command cmd) {
        if (cmd.userId() != null) {
            return directory.findById(cmd.userId()).orElse(null);
        }
        String name = cmd.username() == null ? null : cmd.username().trim();
        if (name == null || name.isEmpty()) {
            return null;
        }
        Optional<UserProfile> byName = directory.findByUsername(name);
        if (byName.isPresent()) {
            return byName.get();
        }
        // 兼容旧客户端：只传 {userId: 1001} 时也可以登录。
        if (name.chars().allMatch(Character::isDigit) && name.length() <= 18) {
            try {
                return directory.findById(Long.parseLong(name)).orElse(null);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
