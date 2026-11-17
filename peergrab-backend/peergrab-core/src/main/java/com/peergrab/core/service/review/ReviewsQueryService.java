package com.peergrab.core.service.review;

import com.peergrab.core.model.review.UserRating;

import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.model.review.Review;
import com.peergrab.core.repository.review.ReviewRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/** 评价查询：任务评价列表、用户收到的评价、详情页 myReview。 */
@Service
public class ReviewsQueryService {

    private final ReviewRepository reviews;
    private final ErrandRepository errands;

    public ReviewsQueryService(ReviewRepository reviews, ErrandRepository errands) {
        this.reviews = reviews;
        this.errands = errands;
    }

    public record UserReviews(long userId, double ratingAvg, int ratingCount,
                              List<Review> reviews) {
    }

    public List<Review> reviewsOfErrand(long errandId) {
        errands.findById(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + errandId));
        return reviews.findByErrand(errandId);
    }

    /** 详情页用：当前请求者是否已评过、评了什么。 */
    public Optional<Review> reviewOf(long errandId, long reviewerId) {
        if (errandId <= 0 || reviewerId <= 0) {
            return Optional.empty();
        }
        return reviews.findByErrandAndReviewer(errandId, reviewerId);
    }

    public UserReviews reviewsOfUser(long userId, int page, int size) {
        if (userId <= 0) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "用户 ID 必须为正数");
        }
        int boundedSize = Math.min(Math.max(size, 1), 50);
        int boundedPage = Math.min(Math.max(page, 0), 1000);
        UserRating rating = reviews.findUserRating(userId)
                .orElseThrow(() -> new BizException(ErrorCode.USER_NOT_FOUND, "userId=" + userId));
        return new UserReviews(userId, rating.ratingAvg(), rating.ratingCount(),
                reviews.findByReviewee(userId, boundedPage * boundedSize, boundedSize));
    }
}
