package com.peergrab.core.model.review;

import com.peergrab.core.model.review.Review;
import com.peergrab.core.model.review.ReviewerRole;

import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ReviewModelTest {

    private static Review review(int rating, String content, List<String> tags) {
        return new Review(1L, 10L, 1001L, 2001L, ReviewerRole.PUBLISHER,
                rating, content, tags, Instant.now());
    }

    @Test
    @DisplayName("评分 1..5 之外被拒绝")
    void rating_must_be_between_1_and_5() {
        assertEquals(ErrorCode.INVALID_ARGUMENT,
                assertThrows(BizException.class, () -> review(0, null, null)).code());
        assertEquals(ErrorCode.INVALID_ARGUMENT,
                assertThrows(BizException.class, () -> review(6, null, null)).code());
        assertEquals(5, review(5, null, null).rating());
    }

    @Test
    @DisplayName("不能评价自己")
    void self_review_is_rejected() {
        assertThrows(IllegalArgumentException.class, () -> new Review(
                1L, 10L, 1001L, 1001L, ReviewerRole.PUBLISHER, 5, null, null, Instant.now()));
    }

    @Test
    @DisplayName("内容 <=500 字、标签 <=5 个")
    void content_and_tags_are_bounded() {
        assertEquals(ErrorCode.INVALID_ARGUMENT,
                assertThrows(BizException.class, () -> review(5, "x".repeat(501), null)).code());
        assertEquals(ErrorCode.INVALID_ARGUMENT,
                assertThrows(BizException.class,
                        () -> review(5, null, List.of("a", "b", "c", "d", "e", "f"))).code());
        assertThrows(BizException.class, () -> review(5, null, List.of(" ")));

        Review ok = review(4, "不错", List.of("准时", "礼貌"));
        assertEquals(List.of("准时", "礼貌"), ok.tags());
        assertEquals(List.of(), review(4, null, null).tags(), "null tags 归一化为空列表");
    }
}
