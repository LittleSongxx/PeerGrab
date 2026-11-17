package com.peergrab.core.repository.review;

import com.peergrab.core.model.review.UserRating;

import com.peergrab.core.repository.review.ReviewRepository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peergrab.core.model.review.Review;
import com.peergrab.core.model.review.ReviewerRole;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** 评价仓储（V4 review）。唯一性由 uk_review_errand_reviewer 在数据库层终裁。 */
@Repository
public class JdbcReviewRepository implements ReviewRepository {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<String>> TAGS_TYPE = new TypeReference<>() {};

    private static final RowMapper<Review> MAPPER = (rs, n) -> new Review(
            rs.getLong("id"),
            rs.getLong("errand_id"),
            rs.getLong("reviewer_id"),
            rs.getLong("reviewee_id"),
            ReviewerRole.valueOf(rs.getString("reviewer_role")),
            rs.getInt("rating"),
            rs.getString("content"),
            parseTags(rs.getString("tags")),
            rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;

    public JdbcReviewRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean insert(Review review) {
        try {
            jdbc.update("""
                    INSERT INTO review (id, errand_id, reviewer_id, reviewee_id,
                                        reviewer_role, rating, content, tags)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    review.id(), review.errandId(), review.reviewerId(), review.revieweeId(),
                    review.reviewerRole().name(), review.rating(), review.content(),
                    writeTags(review.tags()));
            return true;
        } catch (DuplicateKeyException duplicate) {
            // 一个任务里每个评价者只能评一次：唯一索引就是并发下的终裁。
            return false;
        }
    }

    @Override
    public List<Review> findByErrand(long errandId) {
        return jdbc.query("""
                SELECT * FROM review WHERE errand_id = ? ORDER BY created_at, id
                """, MAPPER, errandId);
    }

    @Override
    public List<Review> findByReviewee(long revieweeId, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 100) {
            throw new IllegalArgumentException("评价分页参数非法: offset=" + offset + " limit=" + limit);
        }
        return jdbc.query("""
                SELECT * FROM review
                 WHERE reviewee_id = ?
                 ORDER BY created_at DESC, id DESC
                 LIMIT ? OFFSET ?
                """, MAPPER, revieweeId, limit, offset);
    }

    @Override
    public Optional<Review> findByErrandAndReviewer(long errandId, long reviewerId) {
        return jdbc.query("""
                SELECT * FROM review
                 WHERE errand_id = ? AND reviewer_id = ?
                 LIMIT 1
                """, MAPPER, errandId, reviewerId).stream().findFirst();
    }

    @Override
    public UserRating updateUserRating(long userId, int rating) {
        // 一条 UPDATE 完成"读旧均值 + 计算 + 写回"，并发评价不会互相覆盖。
        int updated = jdbc.update("""
                UPDATE app_user
                   SET rating_avg = ROUND((rating_avg * rating_count + ?) / (rating_count + 1), 2),
                       rating_count = rating_count + 1
                 WHERE id = ?
                """, rating, userId);
        if (updated == 0) {
            throw new BizException(ErrorCode.USER_NOT_FOUND, "userId=" + userId);
        }
        return findUserRating(userId).orElseThrow(
                () -> new BizException(ErrorCode.USER_NOT_FOUND, "userId=" + userId));
    }

    @Override
    public Optional<UserRating> findUserRating(long userId) {
        return jdbc.query("""
                SELECT id, rating_avg, rating_count FROM app_user WHERE id = ?
                """, (rs, n) -> new UserRating(
                        rs.getLong("id"),
                        rs.getBigDecimal("rating_avg").doubleValue(),
                        rs.getInt("rating_count")), userId).stream().findFirst();
    }

    private static String writeTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return null;
        }
        try {
            return JSON.writeValueAsString(tags);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("评价标签无法序列化", e);
        }
    }

    private static List<String> parseTags(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            return List.copyOf(JSON.readValue(raw, TAGS_TYPE));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("评价标签 JSON 非法: " + raw, e);
        }
    }
}
