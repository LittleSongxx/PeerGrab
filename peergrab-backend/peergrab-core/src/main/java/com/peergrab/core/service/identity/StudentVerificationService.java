package com.peergrab.core.service.identity;


import com.peergrab.core.model.identity.StudentVerification;
import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.repository.identity.StudentVerificationRepository;
import com.peergrab.core.repository.identity.UserRepository;
import com.peergrab.core.service.query.PageBounds;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 学生认证用例：提交 / 查询 / 管理员审核。
 *
 * <p>审核只允许 PENDING -> APPROVED/REJECTED；驳回必须给理由。
 * 通过后由 StudentVerificationPolicy 在抢单链路做资格校验。</p>
 */
@Service
public class StudentVerificationService {

    private static final int MAX_NAME = 32;
    private static final int MAX_STUDENT_NO = 32;
    private static final int MAX_SCHOOL = 64;
    private static final int MAX_COMMENT = 255;
    private static final int MAX_PAGE_SIZE = 100;

    private final StudentVerificationRepository verifications;
    private final UserRepository directory;
    private final SnowflakeIdGenerator ids;

    public StudentVerificationService(StudentVerificationRepository verifications,
                                      UserRepository directory,
                                      SnowflakeIdGenerator ids) {
        this.verifications = verifications;
        this.directory = directory;
        this.ids = ids;
    }

    public record SubmitCommand(String realName, String studentNo, String school,
                                Long evidenceFileId, BigDecimal gpsLat, BigDecimal gpsLng) {
    }

    public long submit(long userId, SubmitCommand cmd) {
        if (cmd == null) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "请求体为空");
        }
        UserProfile profile = directory.findById(userId)
                .orElseThrow(() -> new BizException(ErrorCode.USER_NOT_FOUND, "userId=" + userId));
        String realName = required(cmd.realName(), MAX_NAME, "realName");
        String studentNo = required(cmd.studentNo(), MAX_STUDENT_NO, "studentNo");
        String school = required(cmd.school(), MAX_SCHOOL, "school");
        if (cmd.gpsLat() != null || cmd.gpsLng() != null) {
            if (cmd.gpsLat() == null || cmd.gpsLng() == null) {
                throw new BizException(ErrorCode.INVALID_ARGUMENT, "gpsLat 与 gpsLng 必须同时提供");
            }
            requireRange(cmd.gpsLat(), -90, 90, "gpsLat");
            requireRange(cmd.gpsLng(), -180, 180, "gpsLng");
        }
        Optional<StudentVerification> existing = verifications.findByUserId(userId);
        if (existing.isPresent() && existing.get().pending()) {
            throw new BizException(ErrorCode.VERIFICATION_ALREADY_PENDING, "userId=" + userId);
        }
        StudentVerification submission = new StudentVerification(
                ids.nextId(), userId, profile.campusId(), realName, studentNo, school,
                cmd.evidenceFileId(), cmd.gpsLat(), cmd.gpsLng(), null,
                StudentVerification.Status.PENDING, null, null, null, null);
        return verifications.submit(submission);
    }

    public Optional<StudentVerification> mine(long userId) {
        return verifications.findByUserId(userId);
    }

    /** 管理员审核列表。status 缺省 PENDING；page/size 有界，避免拖库。 */
    public List<StudentVerification> listByStatus(String statusWire, int page, int size) {
        StudentVerification.Status status = parseStatus(statusWire);
        int safeSize = PageBounds.size(size, MAX_PAGE_SIZE);
        return verifications.listByStatus(status, PageBounds.offset(page, safeSize), safeSize);
    }

    /** 管理员审核：decision 支持 APPROVE/REJECT 或 APPROVED/REJECTED。 */
    public StudentVerification review(long reviewerId, long verificationId,
                                      String decisionWire, String comment) {
        StudentVerification existing = verifications.findById(verificationId)
                .orElseThrow(() -> new BizException(ErrorCode.VERIFICATION_NOT_FOUND,
                        "id=" + verificationId));
        if (!existing.pending()) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "该认证已审核: status=" + existing.status());
        }
        StudentVerification.Status target = parseDecision(decisionWire);
        String trimmed = comment == null ? null : comment.trim();
        if (trimmed != null && trimmed.length() > MAX_COMMENT) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "审核意见最长 255 字符");
        }
        if (target == StudentVerification.Status.REJECTED && (trimmed == null || trimmed.isEmpty())) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "驳回必须填写理由");
        }
        if (trimmed != null && trimmed.isEmpty()) {
            trimmed = null;
        }
        int updated = verifications.review(verificationId, reviewerId, target, trimmed);
        if (updated == 0) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "认证状态已被并发修改");
        }
        return verifications.findById(verificationId)
                .orElseThrow(() -> new BizException(ErrorCode.VERIFICATION_NOT_FOUND,
                        "id=" + verificationId));
    }

    private static StudentVerification.Status parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return StudentVerification.Status.PENDING;
        }
        try {
            return StudentVerification.Status.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "status=" + raw);
        }
    }

    private static StudentVerification.Status parseDecision(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return switch (value) {
            case "APPROVE", "APPROVED" -> StudentVerification.Status.APPROVED;
            case "REJECT", "REJECTED" -> StudentVerification.Status.REJECTED;
            default -> throw new BizException(ErrorCode.INVALID_ARGUMENT, "decision=" + raw);
        };
    }

    private static String required(String value, int max, String field) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty() || trimmed.length() > max) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, field + " 长度须为 1-" + max);
        }
        return trimmed;
    }

    private static void requireRange(BigDecimal value, int min, int max, String field) {
        if (value.compareTo(BigDecimal.valueOf(min)) < 0 || value.compareTo(BigDecimal.valueOf(max)) > 0) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, field + " 越界");
        }
    }
}
