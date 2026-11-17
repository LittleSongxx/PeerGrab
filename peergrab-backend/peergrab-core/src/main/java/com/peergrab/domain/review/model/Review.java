package com.peergrab.domain.review.model;

import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;

import java.time.Instant;
import java.util.List;

/**
 * 任务评价（双向评价中的一条）。
 *
 * <p>一条评价只描述"某个当事人对另一方的评分"，评分 1..5：
 * 4-5 记好评事件、1-2 记差评事件、3 为中性（只影响评分均值，不产生信用事件）。
 * 唯一性（一个任务里每个评价者只能评一次）由 V4 的
 * {@code uk_review_errand_reviewer} 唯一索引在数据库层终裁。</p>
 */
public record Review(long id, long errandId, long reviewerId, long revieweeId,
                     ReviewerRole reviewerRole, int rating, String content,
                     List<String> tags, Instant createdAt) {

    public static final int MIN_RATING = 1;
    public static final int MAX_RATING = 5;
    public static final int MAX_CONTENT_LENGTH = 500;
    public static final int MAX_TAGS = 5;
    public static final int MAX_TAG_LENGTH = 32;

    public Review {
        if (id <= 0 || errandId <= 0 || reviewerId <= 0 || revieweeId <= 0) {
            throw new IllegalArgumentException("评价 ID 与参与方 ID 必须为正数");
        }
        if (reviewerId == revieweeId) {
            throw new IllegalArgumentException("不能评价自己");
        }
        if (reviewerRole == null) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "评价者角色不能为空");
        }
        if (rating < MIN_RATING || rating > MAX_RATING) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT,
                    "评分必须在 " + MIN_RATING + ".." + MAX_RATING + " 之间: " + rating);
        }
        if (content != null && content.length() > MAX_CONTENT_LENGTH) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT,
                    "评价内容不能超过 " + MAX_CONTENT_LENGTH + " 个字符");
        }
        if (tags != null && tags.size() > MAX_TAGS) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT,
                    "评价标签最多 " + MAX_TAGS + " 个");
        }
        List<String> normalizedTags = tags == null ? List.of() : List.copyOf(tags);
        for (String tag : normalizedTags) {
            if (tag == null || tag.isBlank() || tag.length() > MAX_TAG_LENGTH) {
                throw new BizException(ErrorCode.INVALID_ARGUMENT,
                        "单个评价标签必须非空且不超过 " + MAX_TAG_LENGTH + " 个字符");
            }
        }
        tags = normalizedTags;
        if (createdAt == null) {
            throw new IllegalArgumentException("评价时间不能为空");
        }
    }
}
