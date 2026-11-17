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
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
        when(repository.findById(errand.id())).thenReturn(Optional.of(errand));
        when(repository.casAccept(errand.id(), 2001L, errand.version())).thenReturn(1);
        doThrow(new IllegalStateException("Redis unavailable")).when(queue).clear(errand.id());
        var useCase = new ConfirmErrandService(repository, mock(CacheEvictSupport.class),
                mock(RealtimeNotifier.class), queue);

        TransactionSynchronizationManager.initSynchronization();
        try {
            assertDoesNotThrow(() -> useCase.confirm(new ConfirmErrandService.Command(errand.id(), 2001L)));
            verify(queue, never()).clear(errand.id());
            assertDoesNotThrow(() -> TransactionSynchronizationManager.getSynchronizations()
                    .forEach(synchronization -> synchronization.afterCommit()));
            verify(queue).clear(errand.id());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void failed_cas_does_not_clear_candidates() {
        var errand = lockedErrand();
        var repository = mock(ErrandRepository.class);
        var queue = mock(CandidateQueue.class);
        when(repository.findById(errand.id())).thenReturn(Optional.of(errand));
        var useCase = new ConfirmErrandService(repository, mock(CacheEvictSupport.class),
                mock(RealtimeNotifier.class), queue);

        assertThrows(BizException.class,
                () -> useCase.confirm(new ConfirmErrandService.Command(errand.id(), 2001L)));
        verify(queue, never()).clear(errand.id());
    }

    private static Errand lockedErrand() {
        return Errand.rehydrate(10001L, 1L, 1001L, ErrandType.DELIVERY,
                "测试任务", Money.ofCents(100), 1, 2001L, ErrandStatus.LOCKED,
                1, 0, 2L, Instant.now());
    }
}
