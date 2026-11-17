package com.peergrab.application.usecase.review;

import com.peergrab.domain.credit.model.CreditEvent;
import com.peergrab.domain.credit.model.CreditEventType;
import com.peergrab.domain.credit.ports.CreditRepository;
import com.peergrab.domain.errand.model.Errand;
import com.peergrab.domain.errand.model.ErrandStatus;
import com.peergrab.domain.errand.model.ErrandType;
import com.peergrab.domain.errand.ports.ErrandRepository;
import com.peergrab.domain.review.model.ReviewerRole;
import com.peergrab.domain.review.ports.ReviewRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SubmitReviewUseCaseTest {

    private static final long ERRAND_ID = 10L;
    private static final long PUBLISHER = 1001L;
    private static final long RUNNER = 2001L;

    private ErrandRepository errands;
    private ReviewRepository reviews;
    private CreditRepository credits;

    @BeforeEach
    void setUp() {
        errands = mock(ErrandRepository.class);
        reviews = mock(ReviewRepository.class);
        credits = mock(CreditRepository.class);
        when(reviews.insert(any())).thenReturn(true);
        when(reviews.updateUserRating(anyLong(), anyInt())).thenAnswer(invocation ->
                new ReviewRepository.UserRating(
                        ((Number) invocation.getArgument(0)).longValue(),
                        ((Number) invocation.getArgument(1)).doubleValue(), 1));
        when(credits.applyEvent(any())).thenReturn(true);
    }

    private SubmitReviewUseCase useCase() {
        return new SubmitReviewUseCase(errands, reviews, credits,
                new SnowflakeIdGenerator(1), 4, 2, 1, -2);
    }

    private Errand errand(ErrandStatus status) {
        return Errand.rehydrate(ERRAND_ID, 1L, PUBLISHER, ErrandType.DELIVERY, "任务",
                Money.ofCents(500), 1, RUNNER, status, 1, 0, 1L,
                null, null, null, null, 0);
    }

    private SubmitReviewUseCase.Command command(long reviewer, int rating) {
        return new SubmitReviewUseCase.Command(ERRAND_ID, reviewer, rating, "ok", List.of("准时"));
    }

    @Test
    @DisplayName("只有 SETTLED/REFUNDED 可以评价")
    void only_terminal_status_can_be_reviewed() {
        when(errands.findById(ERRAND_ID)).thenReturn(Optional.of(errand(ErrandStatus.PUBLISHED)));
        assertEquals(ErrorCode.REVIEW_NOT_ALLOWED,
                assertThrows(BizException.class,
                        () -> useCase().submit(command(PUBLISHER, 5))).code());
        verifyNoInteractions(credits);
    }

    @Test
    @DisplayName("非交易当事人不能评价")
    void non_party_cannot_review() {
        when(errands.findById(ERRAND_ID)).thenReturn(Optional.of(errand(ErrandStatus.SETTLED)));
        assertEquals(ErrorCode.REVIEW_NOT_ALLOWED,
                assertThrows(BizException.class,
                        () -> useCase().submit(command(3001L, 5))).code());
        verify(reviews, never()).insert(any());
    }

    @Test
    @DisplayName("发单人对跑腿好评：评分快照 + REVIEW_GOOD(+1) + biz_no=review:{id}")
    void publisher_good_review_updates_rating_and_credit() {
        when(errands.findById(ERRAND_ID)).thenReturn(Optional.of(errand(ErrandStatus.SETTLED)));

        SubmitReviewUseCase.Result result = useCase().submit(command(PUBLISHER, 5));

        assertEquals(ReviewerRole.PUBLISHER, result.review().reviewerRole());
        assertEquals(RUNNER, result.review().revieweeId());
        assertEquals(CreditEventType.REVIEW_GOOD, result.creditEvent());
        assertEquals(1, result.creditDelta());
        verify(reviews).updateUserRating(RUNNER, 5);

        ArgumentCaptor<CreditEvent> event = ArgumentCaptor.forClass(CreditEvent.class);
        verify(credits).applyEvent(event.capture());
        assertEquals("review:" + result.review().id(), event.getValue().bizNo());
        assertEquals(CreditEventType.REVIEW_GOOD, event.getValue().type());
        assertEquals(1, event.getValue().delta());
        assertEquals(RUNNER, event.getValue().userId());
        assertEquals("REVIEW", event.getValue().refType());
        assertEquals(result.review().id(), event.getValue().refId());
    }

    @Test
    @DisplayName("跑腿对发单人差评：REVIEW_BAD(-2)")
    void runner_bad_review_triggers_bad_credit() {
        when(errands.findById(ERRAND_ID)).thenReturn(Optional.of(errand(ErrandStatus.REFUNDED)));

        SubmitReviewUseCase.Result result = useCase().submit(command(RUNNER, 1));

        assertEquals(ReviewerRole.RUNNER, result.review().reviewerRole());
        assertEquals(PUBLISHER, result.review().revieweeId());
        assertEquals(CreditEventType.REVIEW_BAD, result.creditEvent());
        assertEquals(-2, result.creditDelta());
        verify(reviews).updateUserRating(PUBLISHER, 1);
    }

    @Test
    @DisplayName("3 分中性：只影响评分快照，不产生信用事件")
    void neutral_rating_does_not_emit_credit_event() {
        when(errands.findById(ERRAND_ID)).thenReturn(Optional.of(errand(ErrandStatus.SETTLED)));

        SubmitReviewUseCase.Result result = useCase().submit(command(PUBLISHER, 3));

        assertNull(result.creditEvent());
        assertEquals(0, result.creditDelta());
        verify(credits, never()).applyEvent(any());
        verify(reviews).updateUserRating(RUNNER, 3);
    }

    @Test
    @DisplayName("重复评价：唯一索引终裁返回 ALREADY_REVIEWED，不再改评分/信用")
    void duplicate_review_is_rejected() {
        when(errands.findById(ERRAND_ID)).thenReturn(Optional.of(errand(ErrandStatus.SETTLED)));
        when(reviews.insert(any())).thenReturn(false);

        assertEquals(ErrorCode.ALREADY_REVIEWED,
                assertThrows(BizException.class,
                        () -> useCase().submit(command(PUBLISHER, 5))).code());
        verify(reviews, never()).updateUserRating(anyLong(), anyInt());
        verify(credits, never()).applyEvent(any());
    }

    @Test
    @DisplayName("阈值来自配置：good=5 时 4 分只算中性")
    void thresholds_are_configurable() {
        when(errands.findById(ERRAND_ID)).thenReturn(Optional.of(errand(ErrandStatus.SETTLED)));
        SubmitReviewUseCase configured = new SubmitReviewUseCase(errands, reviews, credits,
                new SnowflakeIdGenerator(1), 5, 1, 1, -2);

        SubmitReviewUseCase.Result result = configured.submit(command(PUBLISHER, 4));

        assertNull(result.creditEvent());
        verify(credits, never()).applyEvent(any());
    }

    @Test
    @DisplayName("阈值配置非法（good<=bad）在构造期失败")
    void invalid_threshold_config_fails_fast() {
        assertThrows(IllegalArgumentException.class, () -> new SubmitReviewUseCase(
                errands, reviews, credits, new SnowflakeIdGenerator(1), 2, 2, 1, -2));
    }
}
