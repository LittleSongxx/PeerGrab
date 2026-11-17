package com.peergrab.web.controller;

import com.peergrab.core.repository.review.ReviewRepository;

import com.peergrab.core.service.review.ReviewsQueryService;
import com.peergrab.core.service.review.SubmitReviewService;
import com.peergrab.core.model.review.Review;
import com.peergrab.web.auth.CurrentUser;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务双向评价接口。
 *
 * <p>POST /api/errands/{id}/reviews —— 发单人或跑腿在任务终态后评价对方；
 * GET  /api/errands/{id}/reviews —— 任务下的两条评价（公开）；
 * GET  /api/users/{id}/reviews  —— 某个用户收到的评价 + 评分快照（公开资料页）。
 * 身份一律来自 AuthInterceptor 注入的 CurrentUser，不从请求体信任 reviewerId。</p>
 */
@RestController
public class ReviewController {

    private final SubmitReviewService submitUseCase;
    private final ReviewsQueryService queryUseCase;

    public ReviewController(SubmitReviewService submitUseCase, ReviewsQueryService queryUseCase) {
        this.submitUseCase = submitUseCase;
        this.queryUseCase = queryUseCase;
    }

    public record ReviewRequest(Integer rating, String content, List<String> tags) {
    }

    @PostMapping("/api/errands/{errandId}/reviews")
    public Result<Map<String, Object>> submit(@PathVariable long errandId,
                                              @RequestBody(required = false) ReviewRequest req) {
        long reviewerId = CurrentUser.get();
        if (req == null || req.rating() == null) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "评分不能为空");
        }
        SubmitReviewService.Result result = submitUseCase.submit(
                new SubmitReviewService.Command(errandId, reviewerId, req.rating(),
                        req.content(), req.tags()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("review", reviewView(result.review()));
        data.put("revieweeRating", ratingView(result.revieweeRating()));
        data.put("creditEvent", result.creditEvent() == null ? null : result.creditEvent().name());
        data.put("creditDelta", result.creditDelta());
        data.putAll(reviewView(result.review()));
        return Result.ok(data);
    }

    @GetMapping("/api/errands/{errandId}/reviews")
    public Result<List<Map<String, Object>>> ofErrand(@PathVariable long errandId) {
        CurrentUser.get();
        return Result.ok(queryUseCase.reviewsOfErrand(errandId).stream()
                .map(ReviewController::reviewView)
                .toList());
    }

    @GetMapping("/api/users/{userId}/reviews")
    public Result<List<Map<String, Object>>> ofUser(@PathVariable long userId,
                                                    @RequestParam(defaultValue = "0") int page,
                                                    @RequestParam(defaultValue = "20") int size) {
        CurrentUser.get();
        ReviewsQueryService.UserReviews reviews = queryUseCase.reviewsOfUser(userId, page, size);
        return Result.ok(reviews.reviews().stream()
                .map(ReviewController::reviewView)
                .toList());
    }

    /** 评价的统一展示结构；presentation 内多个接口共用，避免字段口径漂移。 */
    static Map<String, Object> reviewView(Review review) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", String.valueOf(review.id()));
        view.put("errandId", String.valueOf(review.errandId()));
        view.put("reviewerId", String.valueOf(review.reviewerId()));
        view.put("revieweeId", String.valueOf(review.revieweeId()));
        view.put("reviewerRole", review.reviewerRole().name());
        view.put("rating", review.rating());
        view.put("content", review.content());
        view.put("tags", review.tags());
        view.put("time", review.createdAt().toString());
        // 前端 Phase 9 契约字段别名（保留旧字段兼容）。
        view.put("fromUserId", String.valueOf(review.reviewerId()));
        view.put("toUserId", String.valueOf(review.revieweeId()));
        view.put("comment", review.content());
        view.put("createdAt", review.createdAt().toString());
        return view;
    }

    private static Map<String, Object> ratingView(com.peergrab.core.repository.review.ReviewRepository.UserRating rating) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("userId", String.valueOf(rating.userId()));
        view.put("ratingAvg", rating.ratingAvg());
        view.put("ratingCount", rating.ratingCount());
        return view;
    }
}
