package com.peergrab.core.repository.identity;

import com.peergrab.core.model.identity.StudentVerification;

import java.util.List;
import java.util.Optional;

/** 学生认证端口。一用户一记录；重新提交覆盖为 PENDING。 */
public interface StudentVerificationRepository {

    Optional<StudentVerification> findByUserId(long userId);

    Optional<StudentVerification> findById(long id);

    boolean isApproved(long userId);

    default boolean isCurrentlyApproved(long userId) {
        return isApproved(userId);
    }

    /** 新建或覆盖（PENDING 状态由实现方保证）；返回记录 id。 */
    long submit(StudentVerification submission);

    /** 按状态分页（管理员审核列表）。 */
    List<StudentVerification> listByStatus(StudentVerification.Status status, int offset, int limit);

    /** 仅允许 PENDING -> APPROVED/REJECTED；返回影响行数。 */
    int review(long id, long reviewerId, StudentVerification.Status target, String comment);
}
