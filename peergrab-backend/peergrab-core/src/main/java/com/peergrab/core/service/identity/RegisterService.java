package com.peergrab.core.service.identity;

import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.repository.identity.CredentialRepository;
import com.peergrab.core.integration.auth.PasswordHasher;
import com.peergrab.core.repository.identity.UserRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * 注册用例：用户名唯一 + 密码 BCrypt 落库 + 授予 USER 角色。
 *
 * <p>注册本身不自动登录；presentation 层注册成功后可复用登录流程签发 token。</p>
 */
@Service
public class RegisterService {

    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[A-Za-z0-9_]{3,32}$");
    private static final int MIN_PASSWORD_LENGTH = 8;
    /** BCrypt 只取前 72 字节，超长密码必须显式拒绝而不是静默截断。 */
    private static final int MAX_PASSWORD_BYTES = 72;
    private static final int MAX_NICKNAME_LENGTH = 32;

    private final UserRepository directory;
    private final CredentialRepository credentials;
    private final PasswordHasher hasher;

    public RegisterService(UserRepository directory,
                           CredentialRepository credentials,
                           PasswordHasher hasher) {
        this.directory = directory;
        this.credentials = credentials;
        this.hasher = hasher;
    }

    public record Command(String username, String password, String nickname, Long campusId) {
    }

    @Transactional(rollbackFor = Exception.class)
    public UserProfile register(Command cmd) {
        if (cmd == null) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "请求体为空");
        }
        String username = cmd.username() == null ? "" : cmd.username().trim();
        if (!USERNAME_PATTERN.matcher(username).matches()) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "用户名须为 3-32 位字母/数字/下划线");
        }
        String password = cmd.password() == null ? "" : cmd.password();
        if (password.length() < MIN_PASSWORD_LENGTH
                || password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "密码须为 8-72 字节");
        }
        long campusId = cmd.campusId() == null ? 1L : cmd.campusId();
        if (campusId <= 0) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "campusId 必须为正数");
        }
        String nickname = cmd.nickname() == null ? "" : cmd.nickname().trim();
        if (nickname.length() > MAX_NICKNAME_LENGTH) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "昵称最长 32 字符");
        }
        if (nickname.isEmpty()) {
            nickname = "同学" + username;
        }
        if (directory.findByUsername(username).isPresent()) {
            throw new BizException(ErrorCode.USERNAME_TAKEN, "username=" + username);
        }
        UserProfile profile;
        try {
            profile = directory.register(username, nickname, campusId);
        } catch (DuplicateKeyException e) {
            // 并发注册同名：唯一索引兜底，语义仍是“用户名已被占用”。
            throw new BizException(ErrorCode.USERNAME_TAKEN, "username=" + username);
        }
        credentials.upsert(profile.id(), hasher.hash(password));
        return profile;
    }
}
