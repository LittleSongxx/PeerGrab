package com.peergrab.core.service.review;

import com.peergrab.core.model.review.UserRating;

import com.peergrab.shared.Result;

import com.peergrab.core.model.credit.CreditEvent;
import com.peergrab.core.model.credit.CreditEventType;
import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.model.review.Review;
import com.peergrab.core.model.review.ReviewerRole;
import com.peergrab.core.repository.review.ReviewRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * 提交评价用例：评价 + 被评价人评分快照 + 信用事件，同一本地事务。
 *
 * <p>规则（与 V4 迁移的约束一一对应）：</p>
 * <ul>
 *   <li>只有终态任务可评价：SETTLED / REFUNDED；</li>
 *   <li>评价人必须是交易当事人：发单人评跑腿，或记录在案的跑腿评发单人；</li>
 *   <li>一个任务里每个评价者只能评一次（应用层先按唯一索引终裁，重复提交返回 ALREADY_REVIEWED）；</li>
 *   <li>评分 4-5 → REVIEW_GOOD、1-2 → REVIEW_BAD、3 中性；信用事件 biz_no = review:{reviewId}，
 *       delta 取配置 peergrab.review.credit-good/credit-bad；</li>
 *   <li>app_user.rating_avg/rating_count 与评价同事务更新，避免"评价成功但评分没变"。</li>
 * </ul>
 */
@Service
public class SubmitReviewService {

    private static final Logger log = LoggerFactory.getLogger(SubmitReviewService.class);

    private final ErrandRepository errands;
    private final ReviewRepository reviews;
    private final CreditRepository credits;
    private final SnowflakeIdGenerator ids;
    private final int goodThreshold;
    private final int badThreshold;
    private final int creditGoodDelta;
    private final int creditBadDelta;

    public SubmitReviewService(ErrandRepository errands,
                               ReviewRepository reviews,
                               CreditRepository credits,
                               SnowflakeIdGenerator ids,
                               @Value("${peergrab.review.good-threshold:4}") int goodThreshold,
                               @Value("${peergrab.review.bad-threshold:2}") int badThreshold,
                               @Value("${peergrab.review.credit-good:1}") int creditGoodDelta,
                               @Value("${peergrab.review.credit-bad:-2}") int creditBadDelta) {
        if (goodThreshold <= badThreshold) {
            throw new IllegalArgumentException(
                    "评价阈值必须 good > bad: good=" + goodThreshold + " bad=" + badThreshold);
        }
        this.errands = errands;
        this.reviews = reviews;
        this.credits = credits;
        this.ids = ids;
        this.goodThreshold = goodThreshold;
        this.badThreshold = badThreshold;
        this.creditGoodDelta = creditGoodDelta;
        this.creditBadDelta = creditBadDelta;
    }

    /** 响应里带上被评价人最新评分快照与是否触发信用事件，便于前端即时刷新。 */
    public record Result(Review review, UserRating revieweeRating,
                         CreditEventType creditEvent, int creditDelta) {
    }

    public record Command(long errandId, long reviewerId, Integer rating,
                          String content, List<String> tags) {
    }

    @Transactional(rollbackFor = Exception.class)
    public Result submit(Command cmd) {
        if (cmd == null || cmd.errandId() <= 0 || cmd.reviewerId() <= 0) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "任务 ID 与评价人 ID 必须为正数");
        }
        if (cmd.rating() == null) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "评分不能为空");
        }

        Errand errand = errands.findById(cmd.errandId())
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND,
                        "id=" + cmd.errandId()));
        if (errand.status() != ErrandStatus.SETTLED
                && errand.status() != ErrandStatus.REFUNDED) {
            throw new BizException(ErrorCode.REVIEW_NOT_ALLOWED,
                    "只有已结算或已退款的任务可以评价，当前=" + errand.status());
        }

        long publisherId = errand.publisherId();
        Long grabberId = errand.grabberId();
        ReviewerRole role;
        long revieweeId;
        if (cmd.reviewerId() == publisherId) {
            if (grabberId == null) {
                throw new BizException(ErrorCode.REVIEW_NOT_ALLOWED, "任务没有可评价的跑腿");
            }
            role = ReviewerRole.PUBLISHER;
            revieweeId = grabberId;
        } else if (grabberId != null && cmd.reviewerId() == grabberId) {
            role = ReviewerRole.RUNNER;
            revieweeId = publisherId;
        } else {
            throw new BizException(ErrorCode.REVIEW_NOT_ALLOWED,
                    "只有发单人与跑腿可以评价, reviewer=" + cmd.reviewerId());
        }

        Instant now = Instant.now();
        Review review = new Review(ids.nextId(), cmd.errandId(), cmd.reviewerId(), revieweeId,
                role, cmd.rating(), trimToNull(cmd.content()), cmd.tags(), now);
        if (!reviews.insert(review)) {
            throw new BizException(ErrorCode.ALREADY_REVIEWED,
                    "errandId=" + cmd.errandId() + " reviewer=" + cmd.reviewerId());
        }
        UserRating rating =
                reviews.updateUserRating(revieweeId, cmd.rating());

        CreditEventType creditEvent = null;
        int creditDelta = 0;
        if (cmd.rating() >= goodThreshold) {
            creditEvent = CreditEventType.REVIEW_GOOD;
            creditDelta = creditGoodDelta;
        } else if (cmd.rating() <= badThreshold) {
            creditEvent = CreditEventType.REVIEW_BAD;
            creditDelta = creditBadDelta;
        }
        if (creditEvent != null) {
            boolean applied = credits.applyEvent(new CreditEvent(
                    ids.nextId(), "review:" + review.id(), revieweeId, creditEvent,
                    creditDelta, "REVIEW", review.id(), Instant.now()));
            if (!applied) {
                // review:{reviewId} 是全局唯一业务号，正常不可能重复；重复说明记录已存在，按幂等成功处理。
                log.warn("评价信用事件已存在，跳过重复计分 reviewId={}", review.id());
            }
        }
        return new Result(review, rating, creditEvent, creditDelta);
    }

    private static String trimToNull(String content) {
        if (content == null) {
            return null;
        }
        String trimmed = content.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
