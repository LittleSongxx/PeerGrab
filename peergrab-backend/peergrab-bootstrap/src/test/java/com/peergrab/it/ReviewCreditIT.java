package com.peergrab.it;

import java.util.UUID;


import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 评价与信用联动集成测试（Phase 5）：
 * 已结算任务 → 双方评价 → 校验 review / app_user 评分快照 / credit_event；
 * 重复评价被唯一索引终裁；1-2 星产生 REVIEW_BAD；3 星中性不产生信用事件。
 *
 * <p>任务用 SQL 直接造 SETTLED 行（评价只依赖终态与交易双方，不需要重复跑一遍发布/履约），
 * 这样测试的副作用只有 review + app_user 评分 + credit_event，清理范围收敛可控。
 * 共享 DB 约束：只删除本用例创建的行，不 truncate；app_user 评分在用例结束后恢复原值。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class ReviewCreditIT {

    private static final long PUBLISHER = 1001L;
    private static final long RUNNER = 2001L;

    @Autowired
    TestRestTemplate rest;
    @Autowired
    JdbcTemplate jdbc;

    private String publisherToken;
    private String runnerToken;
    private long errandId;
    private BigDecimal publisherAvgBefore;
    private int publisherCountBefore;
    private BigDecimal runnerAvgBefore;
    private int runnerCountBefore;

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @BeforeEach
    void setUp() {
        publisherToken = login(PUBLISHER);
        runnerToken = login(RUNNER);

        errandId = 930_000_000_000_000_000L
                + ThreadLocalRandom.current().nextLong(1_000_000_000L);
        jdbc.update("""
                INSERT INTO errand (id, campus_id, publisher_id, grabber_id, type, title,
                                    reward_amount, slot_total, slot_taken, status, round, version)
                VALUES (?, 1, ?, ?, 'DELIVERY', ?, 1200, 1, 1, 'SETTLED', 0, 2)
                """, errandId, PUBLISHER, RUNNER, "review_it_" + errandId);

        Rating publisherRating = rating(PUBLISHER);
        publisherAvgBefore = publisherRating.avg();
        publisherCountBefore = publisherRating.count();
        Rating runnerRating = rating(RUNNER);
        runnerAvgBefore = runnerRating.avg();
        runnerCountBefore = runnerRating.count();
    }

    @AfterEach
    void tearDown() {
        // 只清本用例的行：review → 对应 credit_event → errand；随后恢复共享用户的评分快照。
        List<Long> reviewIds = jdbc.queryForList(
                "SELECT id FROM review WHERE errand_id = ?", Long.class, errandId);
        for (Long reviewId : reviewIds) {
            jdbc.update("DELETE FROM credit_event WHERE biz_no = ?", "review:" + reviewId);
        }
        jdbc.update("DELETE FROM review WHERE errand_id = ?", errandId);
        jdbc.update("DELETE FROM errand WHERE id = ?", errandId);
        restoreRating(PUBLISHER, publisherAvgBefore, publisherCountBefore);
        restoreRating(RUNNER, runnerAvgBefore, runnerCountBefore);
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("发单人 5 星好评：review 落库 + 被评价人评分快照 + credit_event REVIEW_GOOD(+1)")
    void publisher_good_review_updates_rating_and_credit_event() {
        Map<String, Object> body = submitReview(publisherToken, 5, "准时送达");
        assertEquals("OK", body.get("code"), "评价应成功: " + body);

        Map<String, Object> review = reviewOf(body);
        long reviewId = Long.parseLong(String.valueOf(review.get("id")));
        assertEquals("PUBLISHER", review.get("reviewerRole"));
        assertEquals(String.valueOf(RUNNER), String.valueOf(review.get("revieweeId")));
        assertEquals(5, ((Number) review.get("rating")).intValue());

        Map<String, Object> row = jdbc.queryForMap("""
                SELECT reviewer_id, reviewee_id, reviewer_role, rating
                  FROM review WHERE id = ?
                """, reviewId);
        assertEquals(PUBLISHER, ((Number) row.get("reviewer_id")).longValue());
        assertEquals(RUNNER, ((Number) row.get("reviewee_id")).longValue());
        assertEquals("PUBLISHER", row.get("reviewer_role"));
        assertEquals(5, ((Number) row.get("rating")).intValue());

        // app_user 快照：count+1，均值按 SQL 同款公式四舍五入到 2 位
        Rating runnerAfter = rating(RUNNER);
        assertEquals(runnerCountBefore + 1, runnerAfter.count());
        assertEquals(expectedAvg(runnerAvgBefore, runnerCountBefore, 5),
                runnerAfter.avg().setScale(2, RoundingMode.HALF_UP),
                "rating_avg 应按 (旧均值*旧次数+新评分)/(旧次数+1) 更新");

        // 信用事件：biz_no=review:{reviewId}，REVIEW_GOOD +1，ref_type=REVIEW
        Map<String, Object> event = jdbc.queryForMap("""
                SELECT user_id, type, delta, ref_type, ref_id
                  FROM credit_event WHERE biz_no = ?
                """, "review:" + reviewId);
        assertEquals(RUNNER, ((Number) event.get("user_id")).longValue());
        assertEquals("REVIEW_GOOD", event.get("type"));
        assertEquals(1, ((Number) event.get("delta")).intValue());
        assertEquals("REVIEW", event.get("ref_type"));
        assertEquals(reviewId, ((Number) event.get("ref_id")).longValue());

        // 发单人自己的评分不受影响
        assertEquals(publisherCountBefore, rating(PUBLISHER).count());
    }

    @Test
    @DisplayName("同一评价者重复提交：唯一索引终裁 ALREADY_REVIEWED，不重复计分")
    void duplicate_review_is_rejected_by_unique_index() {
        assertEquals("OK", submitReview(publisherToken, 5, "第一次").get("code"));

        Map<String, Object> duplicate = submitReview(publisherToken, 1, "第二次");
        assertEquals("ALREADY_REVIEWED", duplicate.get("code"), "重复评价应被拒绝: " + duplicate);

        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM review WHERE errand_id = ? AND reviewer_id = ?",
                Integer.class, errandId, PUBLISHER));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM credit_event WHERE ref_type = 'REVIEW' AND ref_id IN
                  (SELECT id FROM review WHERE errand_id = ?)
                """, Integer.class, errandId), "重复评价不能产生第二条信用事件");
        assertEquals(runnerCountBefore + 1, rating(RUNNER).count(), "评分快照只加一次");
    }

    @Test
    @DisplayName("跑腿 1 星差评：REVIEW_BAD(-2)，被评价人是发单人")
    void runner_bad_review_triggers_bad_credit() {
        Map<String, Object> body = submitReview(runnerToken, 1, "未按约定送达");
        assertEquals("OK", body.get("code"), "评价应成功: " + body);

        Map<String, Object> review = reviewOf(body);
        long reviewId = Long.parseLong(String.valueOf(review.get("id")));
        assertEquals("RUNNER", review.get("reviewerRole"));
        assertEquals(String.valueOf(PUBLISHER), String.valueOf(review.get("revieweeId")));

        Map<String, Object> event = jdbc.queryForMap("""
                SELECT user_id, type, delta FROM credit_event WHERE biz_no = ?
                """, "review:" + reviewId);
        assertEquals(PUBLISHER, ((Number) event.get("user_id")).longValue());
        assertEquals("REVIEW_BAD", event.get("type"));
        assertEquals(-2, ((Number) event.get("delta")).intValue());

        Rating publisherAfter = rating(PUBLISHER);
        assertEquals(publisherCountBefore + 1, publisherAfter.count());
        assertEquals(expectedAvg(publisherAvgBefore, publisherCountBefore, 1),
                publisherAfter.avg().setScale(2, RoundingMode.HALF_UP));
    }

    @Test
    @DisplayName("3 星中性：只更新评分快照，不产生信用事件")
    void neutral_rating_does_not_emit_credit_event() {
        Map<String, Object> body = submitReview(publisherToken, 3, "一般");
        assertEquals("OK", body.get("code"), "评价应成功: " + body);
        long reviewId = Long.parseLong(String.valueOf(reviewOf(body).get("id")));

        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM credit_event WHERE biz_no = ?",
                Integer.class, "review:" + reviewId), "3 分不应产生信用事件");
        assertEquals(runnerCountBefore + 1, rating(RUNNER).count());
    }

    @Test
    @DisplayName("非交易当事人不能评价（失败分支）")
    void outsider_cannot_review() {
        String outsiderToken = login(2002L);
        Map<String, Object> body = submitReview(outsiderToken, 5, "路过");
        assertEquals("REVIEW_NOT_ALLOWED", body.get("code"), "非当事人评价应被拒绝: " + body);
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM review WHERE errand_id = ?", Integer.class, errandId));
    }

    // ---------------------------------------------------------------- helpers

    @SuppressWarnings("unchecked")
    private Map<String, Object> submitReview(String token, int rating, String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.set("Content-Type", "application/json");
        var response = rest.exchange("/api/errands/" + errandId + "/reviews", HttpMethod.POST,
                new HttpEntity<>(Map.of("rating", rating,
                        "content", content,
                        "tags", List.of("集成测试")), headers), Map.class);
        assertEquals(200, response.getStatusCode().value());
        assertNotNull(response.getBody());
        return response.getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> reviewOf(Map<String, Object> submitBody) {
        Map<String, Object> data = (Map<String, Object>) submitBody.get("data");
        assertNotNull(data, "评价响应缺少 data: " + submitBody);
        return (Map<String, Object>) data.get("review");
    }

    @SuppressWarnings("unchecked")
    private String login(long userId) {
        var response = rest.postForEntity("/api/auth/login",
                Map.of("userId", userId, "password", passwordOf(userId)), Map.class);
        assertEquals(200, response.getStatusCode().value(), "登录失败: " + response.getBody());
        Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
        String token = (String) data.get("token");
        assertNotNull(token, "登录响应缺少 token: " + response.getBody());
        return token;
    }

    private static String passwordOf(long userId) {
        return switch ((int) userId) {
            case 1001 -> "integration-publisher-password";
            case 2001 -> "integration-runner-2001-password";
            case 2002 -> "integration-runner-2002-password";
            case 9001 -> "integration-arbitrator-password";
            default -> throw new IllegalArgumentException("no demo password for " + userId);
        };
    }

    private Rating rating(long userId) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT rating_avg, rating_count FROM app_user WHERE id = ?", userId);
        return new Rating(((BigDecimal) row.get("rating_avg")).setScale(2, RoundingMode.HALF_UP),
                ((Number) row.get("rating_count")).intValue());
    }

    private void restoreRating(long userId, BigDecimal avg, int count) {
        jdbc.update("UPDATE app_user SET rating_avg = ?, rating_count = ? WHERE id = ?",
                avg, count, userId);
    }

    /** 与 JdbcReviewRepository.updateUserRating 的 SQL 同款：ROUND((avg*count+rating)/(count+1), 2)。 */
    private static BigDecimal expectedAvg(BigDecimal previousAvg, int previousCount, int rating) {
        return previousAvg.multiply(BigDecimal.valueOf(previousCount))
                .add(BigDecimal.valueOf(rating))
                .divide(BigDecimal.valueOf(previousCount + 1L), 2, RoundingMode.HALF_UP)
                .setScale(2, RoundingMode.HALF_UP);
    }

    private record Rating(BigDecimal avg, int count) {
    }
}
