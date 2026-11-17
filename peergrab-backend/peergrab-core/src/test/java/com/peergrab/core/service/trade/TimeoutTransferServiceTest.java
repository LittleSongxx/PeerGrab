package com.peergrab.core.service.trade;

import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.repository.errand.ErrandQueryRepository;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.integration.grab.CandidateQueue;
import com.peergrab.core.integration.grab.GrabSlotStore;
import com.peergrab.shared.Money;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TimeoutTransferServiceTest {

    @Test
    void skips_candidate_whose_credit_fell_below_threshold() {
        var fixture = new Fixture();
        var first = new CandidateQueue.Candidate(2002L, 10.0, "lease-1");
        var second = new CandidateQueue.Candidate(2003L, 20.0, "lease-2");
        when(fixture.queue.pollBest(10001L)).thenReturn(
                Optional.of(first), Optional.of(second));
        when(fixture.credit.scoreOf(2002L)).thenReturn(20);
        when(fixture.credit.scoreOf(2003L)).thenReturn(60);
        when(fixture.step.transfer(fixture.errand, 2003L))
                .thenReturn(new TimeoutTransferStep.StepResult(true, null));

        assertEquals(TimeoutTransferService.Outcome.TRANSFERRED,
                fixture.useCase.handleTimeout(10001L, 0));
        verify(fixture.step, never()).transfer(fixture.errand, 2002L);
        verify(fixture.step).transfer(fixture.errand, 2003L);
        verify(fixture.queue).acknowledge(10001L, first);
        verify(fixture.queue).acknowledge(10001L, second);
        verify(fixture.cache).evictAfterCommit(10001L);
    }

    @Test
    void early_message_does_not_take_a_candidate() {
        var fixture = new Fixture();
        when(fixture.errands.confirmTimeoutDue(10001L, 0)).thenReturn(false);

        assertEquals(TimeoutTransferService.Outcome.SKIPPED,
                fixture.useCase.handleTimeout(10001L, 0));
        verifyNoInteractions(fixture.queue);
    }

    @Test
    void failed_cas_restores_candidate_with_original_score() {
        var fixture = new Fixture();
        var candidate = new CandidateQueue.Candidate(2002L, 12.5, "lease-1");
        when(fixture.queue.pollBest(10001L)).thenReturn(
                Optional.of(candidate));
        when(fixture.credit.scoreOf(2002L)).thenReturn(60);
        when(fixture.step.transfer(fixture.errand, 2002L))
                .thenReturn(TimeoutTransferStep.StepResult.skipped());

        assertEquals(TimeoutTransferService.Outcome.SKIPPED,
                fixture.useCase.handleTimeout(10001L, 0));
        verify(fixture.queue).release(10001L, candidate);
    }

    @Test
    void leased_candidate_prevents_premature_revert() {
        var fixture = new Fixture();
        when(fixture.queue.pollBest(10001L)).thenReturn(Optional.empty());
        when(fixture.queue.size(10001L)).thenReturn(1L);

        assertEquals(TimeoutTransferService.Outcome.SKIPPED,
                fixture.useCase.handleTimeout(10001L, 0));
        verify(fixture.step, never()).revert(any());
    }

    @Test
    void transaction_quota_rejection_discards_candidate_and_tries_next() {
        var fixture = new Fixture();
        var first = new CandidateQueue.Candidate(2002L, 10.0, "lease-1");
        var second = new CandidateQueue.Candidate(2003L, 20.0, "lease-2");
        when(fixture.queue.pollBest(10001L)).thenReturn(Optional.of(first), Optional.of(second));
        when(fixture.credit.scoreOf(2002L)).thenReturn(60);
        when(fixture.credit.scoreOf(2003L)).thenReturn(60);
        when(fixture.step.transfer(fixture.errand, 2002L))
                .thenReturn(TimeoutTransferStep.StepResult.capacityRejected());
        when(fixture.step.transfer(fixture.errand, 2003L))
                .thenReturn(new TimeoutTransferStep.StepResult(true, null));

        assertEquals(TimeoutTransferService.Outcome.TRANSFERRED,
                fixture.useCase.handleTimeout(10001L, 0));
        verify(fixture.queue).acknowledge(10001L, first);
        verify(fixture.queue).acknowledge(10001L, second);
    }

    @Test
    void revert_invalidates_old_slot_and_candidate_queue() {
        var fixture = new Fixture();
        when(fixture.queue.pollBest(10001L)).thenReturn(Optional.empty());
        when(fixture.step.revert(fixture.errand))
                .thenReturn(new TimeoutTransferStep.StepResult(true, null));

        assertEquals(TimeoutTransferService.Outcome.REVERTED,
                fixture.useCase.handleTimeout(10001L, 0));
        verify(fixture.slot).invalidate(10001L);
        verify(fixture.queue).clear(10001L);
        verify(fixture.slot, never()).rollback(anyLong(), anyLong(), anyString());
    }

    @Test
    void firstTimeoutIsCommittedBeforeBackgroundDispatch() {
        var fixture = new Fixture();
        var send = new TimeoutTransferStep.PendingSend("errand-confirm-timeout",
                "timeout:10001:0", "{}", Instant.now().plusSeconds(300));
        when(fixture.step.enqueueTimeout(10001L, 0, 2L)).thenReturn(send);

        fixture.useCase.scheduleFirstTimeout(10001L, 0, 2L);

        var order = inOrder(fixture.step, fixture.dispatcher);
        order.verify(fixture.step).enqueueTimeout(10001L, 0, 2L);
        order.verify(fixture.dispatcher).dispatch(send);
    }

    @Test
    void arbitrator_is_never_selected_as_candidate() {
        var fixture = new Fixture();
        var candidate = new CandidateQueue.Candidate(9001L, 5.0, "lease-arb");
        when(fixture.queue.pollBest(10001L)).thenReturn(
                Optional.of(candidate), Optional.empty());
        when(fixture.step.revert(fixture.errand))
                .thenReturn(new TimeoutTransferStep.StepResult(true, null));

        assertEquals(TimeoutTransferService.Outcome.REVERTED,
                fixture.useCase.handleTimeout(10001L, 0));
        verify(fixture.queue).acknowledge(10001L, candidate);
        verify(fixture.step, never()).transfer(any(), anyLong());
    }

    private static final class Fixture {
        final Errand errand = Errand.rehydrate(10001L, 1L, 1001L, ErrandType.DELIVERY,
                "测试任务", Money.ofCents(100), 1, 2001L, ErrandStatus.LOCKED,
                1, 0, 2L, Instant.now());
        final ErrandRepository errands = mock(ErrandRepository.class);
        final CandidateQueue queue = mock(CandidateQueue.class);
        final GrabSlotStore slot = mock(GrabSlotStore.class);
        final TimeoutTransferStep step = mock(TimeoutTransferStep.class);
        final TimeoutMessageDispatcher dispatcher = mock(TimeoutMessageDispatcher.class);
        final CreditRepository credit = mock(CreditRepository.class);
        final CacheEvictSupport cache = mock(CacheEvictSupport.class);
        final ErrandQueryRepository queries = mock(ErrandQueryRepository.class);
        final TimeoutTransferService useCase;

        Fixture() {
            when(errands.findById(10001L)).thenReturn(Optional.of(errand));
            when(errands.confirmTimeoutDue(10001L, 0)).thenReturn(true);
            useCase = new TimeoutTransferService(errands, queue, slot,
                    dispatcher, step,
                    cache, credit, queries,
                    40, 5, 5);
        }
    }
}
