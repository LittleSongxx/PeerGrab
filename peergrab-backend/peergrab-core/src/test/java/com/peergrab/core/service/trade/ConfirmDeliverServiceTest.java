package com.peergrab.core.service.trade;

import com.peergrab.core.repository.errand.LocalMessageRepository;

import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.integration.grab.CandidateQueue;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConfirmDeliverServiceTest {

    private static final long OWNER = 2001L;
    private static final long OTHER = 2002L;

    @Test
    @DisplayName("重复确认只有当前抢中者幂等成功，无关用户不能被当成成功")
    void repeat_confirm_is_scoped_to_current_runner() {
        ErrandRepository errands = mock(ErrandRepository.class);
        Errand accepted = Errand.rehydrate(7L, 1L, 1001L, ErrandType.DELIVERY, "任务",
                Money.ofCents(100), 1, OWNER, ErrandStatus.ACCEPTED, 1, 0, 2L, Instant.now());
        when(errands.findForConfirmation(7L)).thenReturn(Optional.of(accepted));
        ConfirmErrandService service = new ConfirmErrandService(errands,
                updates(), mock(CandidateQueue.class));

        assertDoesNotThrow(() -> service.confirm(new ConfirmErrandService.Command(7L, OWNER)));

        BizException ex = assertThrows(BizException.class,
                () -> service.confirm(new ConfirmErrandService.Command(7L, OTHER)));
        assertEquals(ErrorCode.NOT_CURRENT_GRABBER, ex.code());
        verify(errands, times(2)).findForConfirmation(7L);
    }

    @Test
    @DisplayName("重复送达按幂等成功处理，不再抛非法状态流转")
    void repeat_deliver_is_idempotent() {
        ErrandRepository errands = mock(ErrandRepository.class);
        com.peergrab.core.repository.errand.LocalMessageRepository messages =
                mock(com.peergrab.core.repository.errand.LocalMessageRepository.class);
        Errand delivered = Errand.rehydrate(8L, 1L, 1001L, ErrandType.DELIVERY, "任务",
                Money.ofCents(100), 1, OWNER, ErrandStatus.DELIVERED, 1, 0, 3L,
                Instant.now(), Instant.now(), null, Instant.now().plusSeconds(3600), 0);
        when(errands.findById(8L)).thenReturn(Optional.of(delivered));
        DeliverErrandService service = new DeliverErrandService(errands, messages,
                new SnowflakeIdGenerator(1), updates(), "errand-auto-settle");

        assertDoesNotThrow(() -> service.deliver(8L, OWNER));

        verifyNoInteractions(messages);
    }
    private static ErrandStatusUpdates updates() {
        var tx = org.springframework.transaction.support.TransactionOperations.withoutTransaction();
        var transactions = new TradeTransactions(tx, tx, tx, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        return new ErrandStatusUpdates(transactions,
                mock(CacheEvictSupport.class), mock(RealtimeNotifier.class));
    }
}
