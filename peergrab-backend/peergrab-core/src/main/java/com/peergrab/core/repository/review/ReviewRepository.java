package com.peergrab.core.repository.review;


import com.peergrab.core.model.review.Review;

import java.util.List;
import java.util.Optional;

/**
 * 评价仓储端口。
 *
 * <p>写路径只有"插入一条评价 + 更新被评价人评分快照"；读路径按任务、按被评价人。
 * 唯一性不靠先查后插：uk_review_errand_reviewer 是原子终裁，
 * 并发重复提交时由 insert 返回 false 表达"已评价过"。</p>
 */
public interface ReviewRepository {

    /**
     * 插入评价。
     *
     * @return true 写入成功；false 表示同一 (errandId, reviewerId) 已存在（唯一索引冲突）
     */
    boolean insert(Review review);

    /** 任务下的全部评价，按时间正序。 */
    List<Review> findByErrand(long errandId);

    /** 某个用户收到的评价，按时间倒序分页。 */
    List<Review> findByReviewee(long revieweeId, int offset, int limit);

    /** 某人对某任务的评价（详情页 myReview/hasReviewed）。 */
    Optional<Review> findByErrandAndReviewer(long errandId, long reviewerId);

    /**
     * 把一条新评分并入被评价人的评分快照（app_user.rating_avg/rating_count），
     * 必须与 {@link #insert} 在同一事务内执行。
     *
     * @throws com.peergrab.shared.BizException USER_NOT_FOUND 用户不存在
     */
    UserRating updateUserRating(long userId, int rating);

    Optional<UserRating> findUserRating(long userId);

    record UserRating(long userId, double ratingAvg, int ratingCount) {}
}
