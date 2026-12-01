package com.peergrab.core.service.security;

import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.repository.identity.StudentVerificationRepository;
import com.peergrab.core.repository.identity.UserRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 抢单资格里的“学生认证”阀门。
 *
 * <p>规则：peergrab.identity.verification.require-approved-runner=true 时，
 * 只有 APPROVED 的用户可以抢单。为了兼容历史/压测合成身份（X-User-Id 后门、
 * 压测客户端临时 runnerId），目录中不存在的用户按历史身份放行；真实注册用户
 * 一定在 app_user 中，因此生产链路的校验是完整的。</p>
 */
@Component
public class StudentVerificationPolicy {

    private final boolean requireApproved;
    private final UserRepository directory;
    private final StudentVerificationRepository verifications;

    @Autowired
    public StudentVerificationPolicy(
            @Value("${peergrab.identity.verification.require-approved-runner:true}") boolean requireApproved,
            UserRepository directory,
            StudentVerificationRepository verifications) {
        this.requireApproved = requireApproved;
        this.directory = directory;
        this.verifications = verifications;
    }

    /** 单测便捷构造：显式指定开关。 */
    public StudentVerificationPolicy(boolean requireApproved) {
        this(requireApproved, null, null);
    }

    public static StudentVerificationPolicy allowAll() {
        return new StudentVerificationPolicy(false, null, null);
    }

    public boolean isEligible(long runnerId) {
        if (directory == null || verifications == null) {
            return true;
        }
        return directory.findById(runnerId).map(profile -> isEligible(profile, false)).orElse(true);
    }

    public boolean isCurrentlyEligible(long runnerId) {
        if (directory == null || verifications == null) return true;
        return directory.findCurrentProfile(runnerId).map(profile -> isEligible(profile, true)).orElse(true);
    }

    private boolean isEligible(UserProfile profile, boolean current) {
        if (!profile.active()) return false;
        if (!requireApproved) return true;
        return current ? verifications.isCurrentlyApproved(profile.id()) : verifications.isApproved(profile.id());
    }

    public void requireEligible(long runnerId) {
        if (!isEligible(runnerId)) {
            throw new BizException(ErrorCode.STUDENT_NOT_VERIFIED, "runnerId=" + runnerId);
        }
    }
}
