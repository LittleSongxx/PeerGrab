package com.peergrab.core.repository.identity;

import com.peergrab.core.repository.identity.StudentVerificationRepository;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.peergrab.core.model.identity.StudentVerification;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * 学生认证 JDBC 实现。
 *
 * <p>uk_verification_user 保证一用户一记录：重复提交走 ON DUPLICATE KEY UPDATE
 * 覆盖为 PENDING；并发提交被唯一索引兜住后按“已有待审核”返回。</p>
 */
@Repository
public class JdbcStudentVerificationAdapter implements StudentVerificationRepository {

    private static final RowMapper<StudentVerification> MAPPER = (rs, rowNum) -> new StudentVerification(
            rs.getLong("id"),
            rs.getLong("user_id"),
            rs.getLong("campus_id"),
            rs.getString("real_name"),
            rs.getString("student_no"),
            rs.getString("school"),
            rs.getObject("evidence_file_id") == null ? null : rs.getLong("evidence_file_id"),
            rs.getBigDecimal("gps_lat"),
            rs.getBigDecimal("gps_lng"),
            rs.getObject("gps_distance_m") == null ? null : rs.getInt("gps_distance_m"),
            StudentVerification.Status.fromWire(rs.getString("status")),
            rs.getObject("reviewer_id") == null ? null : rs.getLong("reviewer_id"),
            rs.getString("review_comment"),
            rs.getTimestamp("reviewed_at") == null ? null : rs.getTimestamp("reviewed_at").toInstant(),
            rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;
    private final Cache<Long, Boolean> approvedCache;

    public JdbcStudentVerificationAdapter(JdbcTemplate jdbc,
                                          @Value("${peergrab.identity.verification-cache-ms:1000}") long cacheMillis) {
        this.jdbc = jdbc;
        long ttl = Math.max(0, cacheMillis);
        this.approvedCache = ttl == 0 ? null : Caffeine.newBuilder()
                .maximumSize(10_000)
                .expireAfterWrite(Duration.ofMillis(ttl))
                .build();
    }

    @Override
    public Optional<StudentVerification> findByUserId(long userId) {
        return first(jdbc.query("""
                SELECT id, user_id, campus_id, real_name, student_no, school, evidence_file_id,
                       gps_lat, gps_lng, gps_distance_m, status, reviewer_id, review_comment,
                       reviewed_at, created_at
                  FROM student_verification WHERE user_id = ?
                """, MAPPER, userId));
    }

    @Override
    public Optional<StudentVerification> findById(long id) {
        return first(jdbc.query("""
                SELECT id, user_id, campus_id, real_name, student_no, school, evidence_file_id,
                       gps_lat, gps_lng, gps_distance_m, status, reviewer_id, review_comment,
                       reviewed_at, created_at
                  FROM student_verification WHERE id = ?
                """, MAPPER, id));
    }

    @Override
    public boolean isApproved(long userId) {
        if (approvedCache == null) return loadApproved(userId);
        return approvedCache.get(userId, this::loadApproved);
    }

    @Override
    public boolean isCurrentlyApproved(long userId) {
        return loadApproved(userId);
    }

    private boolean loadApproved(long userId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM student_verification
                 WHERE user_id = ? AND status = 'APPROVED'
                """, Integer.class, userId);
        return count != null && count > 0;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public long submit(StudentVerification submission) {
        // 先锁当前记录，避免并发重复提交都走到 INSERT。
        List<String> existing = jdbc.queryForList("""
                SELECT status FROM student_verification WHERE user_id = ? FOR UPDATE
                """, String.class, submission.userId());
        if (!existing.isEmpty() && StudentVerification.Status.PENDING.name().equals(existing.get(0))) {
            throw new BizException(ErrorCode.VERIFICATION_ALREADY_PENDING, "userId=" + submission.userId());
        }
        try {
            jdbc.update("""
                    INSERT INTO student_verification
                        (id, user_id, campus_id, real_name, student_no, school, evidence_file_id,
                         gps_lat, gps_lng, gps_distance_m, status, reviewer_id, review_comment,
                         reviewed_at, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', NULL, NULL, NULL, NOW(3), NOW(3))
                    ON DUPLICATE KEY UPDATE
                        campus_id = VALUES(campus_id),
                        real_name = VALUES(real_name),
                        student_no = VALUES(student_no),
                        school = VALUES(school),
                        evidence_file_id = VALUES(evidence_file_id),
                        gps_lat = VALUES(gps_lat),
                        gps_lng = VALUES(gps_lng),
                        gps_distance_m = VALUES(gps_distance_m),
                        status = 'PENDING',
                        reviewer_id = NULL,
                        review_comment = NULL,
                        reviewed_at = NULL,
                        updated_at = NOW(3)
                    """,
                    submission.id(), submission.userId(), submission.campusId(),
                    submission.realName(), submission.studentNo(), submission.school(),
                    submission.evidenceFileId(), submission.gpsLat(), submission.gpsLng(),
                    submission.gpsDistanceM());
        } catch (DuplicateKeyException e) {
            // 并发插入：唯一索引兜底，视为已有待审核记录。
            throw new BizException(ErrorCode.VERIFICATION_ALREADY_PENDING, "userId=" + submission.userId());
        }
        if (approvedCache != null) approvedCache.invalidate(submission.userId());
        Long id = jdbc.queryForObject(
                "SELECT id FROM student_verification WHERE user_id = ?", Long.class, submission.userId());
        return id == null ? submission.id() : id;
    }

    @Override
    public List<StudentVerification> listByStatus(StudentVerification.Status status, int offset, int limit) {
        return jdbc.query("""
                SELECT id, user_id, campus_id, real_name, student_no, school, evidence_file_id,
                       gps_lat, gps_lng, gps_distance_m, status, reviewer_id, review_comment,
                       reviewed_at, created_at
                  FROM student_verification
                 WHERE status = ?
                 ORDER BY created_at DESC, id DESC
                 LIMIT ? OFFSET ?
                """, MAPPER, status.name(), Math.max(0, limit), Math.max(0, offset));
    }

    @Override
    public int review(long id, long reviewerId, StudentVerification.Status target, String comment) {
        if (target != StudentVerification.Status.APPROVED
                && target != StudentVerification.Status.REJECTED) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "target=" + target);
        }
        return jdbc.update("""
                UPDATE student_verification
                   SET status = ?, reviewer_id = ?, review_comment = ?, reviewed_at = NOW(3), updated_at = NOW(3)
                 WHERE id = ? AND status = 'PENDING'
                """, target.name(), reviewerId, comment, id);
    }

    private static Optional<StudentVerification> first(List<StudentVerification> rows) {
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 供后续按校区距离校验使用；当前 schema 允许为空。 */
    @SuppressWarnings("unused")
    private static BigDecimal normalized(BigDecimal value) {
        return value;
    }
}
