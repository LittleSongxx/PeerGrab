package com.peergrab.core.service.trade;

import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.integration.grab.CandidateQueue;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.shared.BizException;
import com.peergrab.shared.Money;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class ConfirmErrandServiceTest {

    @Test
    void confirmation_succeeds_even_if_candidate_cleanup_fails() {
        var errand = lockedErrand();
        var repository = mock(ErrandRepository.class);
        var queue = mock(CandidateQueue.class);
        when(repository.findForConfirmation(errand.id())).thenReturn(Optional.of(errand));
        when(repository.casAccept(errand.id(), 2001L, errand.version())).thenReturn(1);
        doThrow(new IllegalStateException("Redis unavailable")).when(queue).clearAfterConfirm(errand.id());
        var service = new ConfirmErrandService(repository, updates(), queue);

        assertDoesNotThrow(() -> service.confirm(new ConfirmErrandService.Command(errand.id(), 2001L)));
        var order = inOrder(queue);
        order.verify(queue).clearInConfirmation(errand.id());
        order.verify(queue).clearAfterConfirm(errand.id());
    }

    @Test
    void failed_cas_does_not_clear_candidates() {
        var errand = lockedErrand();
        var repository = mock(ErrandRepository.class);
        var queue = mock(CandidateQueue.class);
        when(repository.findForConfirmation(errand.id())).thenReturn(Optional.of(errand));
        var service = new ConfirmErrandService(repository, updates(), queue);

        assertThrows(BizException.class,
                () -> service.confirm(new ConfirmErrandService.Command(errand.id(), 2001L)));
        verify(queue, never()).clearAfterConfirm(errand.id());
    }

    private static Errand lockedErrand() {
        return Errand.rehydrate(10001L, 1L, 1001L, ErrandType.DELIVERY,
                "测试任务", Money.ofCents(100), 1, 2001L, ErrandStatus.LOCKED,
                1, 0, 2L, Instant.now());
    }
    private static ErrandStatusUpdates updates() {
        var tx = org.springframework.transaction.support.TransactionOperations.withoutTransaction();
        var transactions = new TradeTransactions(tx, tx, tx, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        return new ErrandStatusUpdates(transactions,
                mock(CacheEvictSupport.class), mock(RealtimeNotifier.class));
    }
}
