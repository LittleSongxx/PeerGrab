package com.peergrab.core.service.identity;

import java.util.HashMap;

import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.identity.StudentVerification;
import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.repository.identity.StudentVerificationRepository;
import com.peergrab.core.repository.identity.UserRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 学生认证用例：提交/重复提交/审核状态机。 */
class StudentVerificationServiceTest {

    private final FakeVerifications verifications = new FakeVerifications();
    private final StudentVerificationService service = new StudentVerificationService(
            verifications, new FakeDirectory(), new SnowflakeIdGenerator(1));

    @Test
    @DisplayName("首次提交落 PENDING；已有待审核时重复提交被拒")
    void submit_then_reject_duplicate_pending() {
        long id = service.submit(2001L, new StudentVerificationService.SubmitCommand(
                "张三", "S001", "演示大学", null, null, null));
        assertTrue(id > 0);
        StudentVerification stored = verifications.findByUserId(2001L).orElseThrow();
        assertEquals(StudentVerification.Status.PENDING, stored.status());
        assertEquals("张三", stored.realName());

        assertEquals(ErrorCode.VERIFICATION_ALREADY_PENDING, assertThrows(BizException.class,
                () -> service.submit(2001L, new StudentVerificationService.SubmitCommand(
                        "张三", "S001", "演示大学", null, null, null))).code());
    }

    @Test
    @DisplayName("字段校验：空姓名/超长学号/非法 GPS 被拒")
    void submit_validates_fields() {
        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(BizException.class,
                () -> service.submit(2001L, new StudentVerificationService.SubmitCommand(
                        " ", "S001", "演示大学", null, null, null))).code());
        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(BizException.class,
                () -> service.submit(2001L, new StudentVerificationService.SubmitCommand(
                        "张三", "S".repeat(40), "演示大学", null, null, null))).code());
        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(BizException.class,
                () -> service.submit(2001L, new StudentVerificationService.SubmitCommand(
                        "张三", "S001", "演示大学", null, new BigDecimal("120"), null))).code());
    }

    @Test
    @DisplayName("审批：通过后 APPROVED；驳回必须带理由；重复审批被拒")
    void review_state_machine() {
        long id = service.submit(2001L, new StudentVerificationService.SubmitCommand(
                "张三", "S001", "演示大学", null, null, null));

        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(BizException.class,
                () -> service.review(9002L, id, "REJECT", " ")).code());

        StudentVerification approved = service.review(9002L, id, "APPROVE", "材料齐全");
        assertEquals(StudentVerification.Status.APPROVED, approved.status());
        assertEquals(9002L, approved.reviewerId());

        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(BizException.class,
                () -> service.review(9002L, id, "REJECT", "再次驳回")).code());
        assertEquals(ErrorCode.VERIFICATION_NOT_FOUND, assertThrows(BizException.class,
                () -> service.review(9002L, 999L, "APPROVE", null)).code());
    }

    @Test
    @DisplayName("列表默认按 PENDING 过滤，非法 status 返回 INVALID_ARGUMENT")
    void list_by_status() {
        service.submit(2001L, new StudentVerificationService.SubmitCommand(
                "张三", "S001", "演示大学", null, null, null));
        assertEquals(1, service.listByStatus(null, 0, 20).size());
        assertEquals(0, service.listByStatus("APPROVED", 0, 20).size());
        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(BizException.class,
                () -> service.listByStatus("WHATEVER", 0, 20)).code());
    }

    // ---------------------------------------------------------------- fakes

    private static final class FakeDirectory implements UserRepository {
        @Override
        public Optional<UserProfile> findById(long userId) {
            return Optional.of(new UserProfile(userId, "user" + userId, "同学", 1L,
                    UserProfile.Status.ACTIVE, BigDecimal.ZERO, 0, Instant.now()));
        }

        @Override
        public Optional<UserProfile> findByUsername(String username) {
            return Optional.empty();
        }

        @Override
        public boolean exists(long userId) {
            return true;
        }

        @Override
        public Set<Role> rolesOf(long userId) {
            return Set.of(Role.USER);
        }

        @Override
        public UserProfile register(String username, String nickname, long campusId) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class FakeVerifications implements StudentVerificationRepository {
        private final Map<Long, StudentVerification> byUser = new LinkedHashMap<>();
        private long nextId = 100;

        @Override
        public Optional<StudentVerification> findByUserId(long userId) {
            return Optional.ofNullable(byUser.get(userId));
        }

        @Override
        public Optional<StudentVerification> findById(long id) {
            return byUser.values().stream().filter(v -> v.id() == id).findFirst();
        }

        @Override
        public boolean isApproved(long userId) {
            return findByUserId(userId).map(StudentVerification::approved).orElse(false);
        }

        @Override
        public long submit(StudentVerification submission) {
            StudentVerification stored = new StudentVerification(++nextId, submission.userId(),
                    submission.campusId(), submission.realName(), submission.studentNo(),
                    submission.school(), submission.evidenceFileId(), submission.gpsLat(),
                    submission.gpsLng(), submission.gpsDistanceM(),
                    StudentVerification.Status.PENDING, null, null, null, Instant.now());
            byUser.put(submission.userId(), stored);
            return stored.id();
        }

        @Override
        public List<StudentVerification> listByStatus(StudentVerification.Status status, int offset, int limit) {
            List<StudentVerification> result = new ArrayList<>();
            for (StudentVerification v : byUser.values()) {
                if (v.status() == status) {
                    result.add(v);
                }
            }
            int from = Math.min(Math.max(0, offset), result.size());
            int to = Math.min(from + Math.max(0, limit), result.size());
            return result.subList(from, to);
        }

        @Override
        public int review(long id, long reviewerId, StudentVerification.Status target, String comment) {
            Optional<StudentVerification> found = findById(id);
            if (found.isEmpty()) {
                return 0;
            }
            StudentVerification current = found.get();
            if (!current.pending()) {
                return 0;
            }
            StudentVerification updated = new StudentVerification(current.id(), current.userId(),
                    current.campusId(), current.realName(), current.studentNo(), current.school(),
                    current.evidenceFileId(), current.gpsLat(), current.gpsLng(),
                    current.gpsDistanceM(), target, reviewerId, comment, Instant.now(),
                    current.createdAt());
            byUser.put(current.userId(), updated);
            return 1;
        }
    }
}
