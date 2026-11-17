package com.peergrab.core.service.identity;

import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.identity.StudentVerification;
import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.repository.identity.StudentVerificationRepository;
import com.peergrab.core.repository.errand.ErrandQueryRepository;
import com.peergrab.core.repository.identity.UserRepository;
import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.Optional;

/** 用户资料查询：/api/users/me 与公开资料 /api/users/{id}。 */
@Service
public class UserQueryService {

    private final UserRepository directory;
    private final StudentVerificationRepository verifications;
    private final ErrandQueryRepository errands;
    private final CreditRepository credits;

    public UserQueryService(UserRepository directory, StudentVerificationRepository verifications,
                            ErrandQueryRepository errands, CreditRepository credits) {
        this.directory = directory;
        this.verifications = verifications;
        this.errands = errands;
        this.credits = credits;
    }

    public Optional<UserProfile> findById(long userId) {
        return directory.findById(userId);
    }

    public Set<Role> rolesOf(long userId) {
        return directory.rolesOf(userId);
    }

    public boolean isApproved(long userId) {
        return verifications.isApproved(userId);
    }

    public int creditScore(long userId) {
        return credits.scoreOf(userId);
    }

    public long completedCount(long userId) {
        return errands.countCompletedByRunner(userId);
    }

    public record View(UserProfile profile, Set<Role> roles, StudentVerification verification) {
    }

    /** 当前登录用户的完整视图：资料 + 角色 + 学生认证（可能没有）。 */
    public View me(long userId) {
        UserProfile profile = requireProfile(userId);
        Set<Role> roles = directory.rolesOf(userId);
        if (roles.isEmpty()) {
            roles = Set.of(Role.USER);
        }
        return new View(profile, roles, verifications.findByUserId(userId).orElse(null));
    }

    /** 公开资料：任何已登录用户可查看，不返回角色与认证细节。 */
    public UserProfile publicProfile(long userId) {
        return requireProfile(userId);
    }

    private UserProfile requireProfile(long userId) {
        return directory.findById(userId)
                .orElseThrow(() -> new BizException(ErrorCode.USER_NOT_FOUND, "userId=" + userId));
    }
}
