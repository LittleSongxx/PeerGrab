package com.peergrab.core.service.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.peergrab.core.integration.cache.*;
import com.peergrab.core.integration.grab.GrabSlotStore;
import com.peergrab.core.model.errand.*;
import com.peergrab.core.model.pricing.*;
import com.peergrab.core.repository.errand.*;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.core.service.pricing.ErrandPricingService;
import com.peergrab.core.service.security.ActorRolePolicy;
import com.peergrab.shared.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static com.peergrab.core.service.trade.PublishTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PublishReplayTest {
    private final ErrandRepository errands = mock(ErrandRepository.class);
    private final PublishRequestRepository requests = mock(PublishRequestRepository.class);
    private final WalletRepository wallets = mock(WalletRepository.class);
    private final ErrandPricingService pricing = mock(ErrandPricingService.class);
    private final PublishErrandService.Command command = new PublishErrandService.Command(
            1, 1001, ErrandType.DELIVERY, "replay", 9999, 1, "same-key", 5101L, 5102L, 1, 1);
    private PublishErrandService service;
    private PublishRequestRepository.Claim completed;
    private ErrandPricingService.Quoted original;

    @BeforeEach
    void setUp() throws Exception {
        original = new ErrandPricingService.Quoted(
                new Quote(1, ErrandType.DELIVERY, 5201, 5101, 5102, 1, 1,
                        170, 1, 200, 100, 0, 300, false, false),
                new CampusBuilding(5101, 1, "pickup", 45.75, 126.68, 6, true),
                new CampusBuilding(5102, 1, "delivery", 45.751, 126.681, 5, true));
        completed = new PublishRequestRepository.Claim(PublishErrandService.payloadHash(command),
                42L, new ObjectMapper().writeValueAsString(original));
        when(errands.findById(42)).thenReturn(Optional.of(Errand.rehydrate(
                42, 1, 1001, ErrandType.DELIVERY, "replay", Money.ofCents(300), 1,
                null, ErrandStatus.CANCELLED, 0, 0, 2, null)));
        service = new PublishErrandService(errands, requests, wallets, mock(GrabSlotStore.class),
                new SnowflakeIdGenerator(3), mock(ErrandCache.class), mock(CacheEvictSupport.class),
                pricing, mock(ActorRolePolicy.class), transactions(), metrics(), 5);
    }

    @Test
    void completedRequestUsesOriginalQuoteAndCurrentStatusWithoutRepricingOrLocking() {
        when(requests.find(1001, "same-key")).thenReturn(Optional.of(completed));
        var replay = service.publish(command);
        assertEquals(42, replay.errandId());
        assertEquals(ErrandStatus.CANCELLED, replay.status());
        assertEquals(300, replay.frozenCents());
        assertEquals(original, replay.quote());
        verifyNoInteractions(pricing, wallets);
        verify(requests, never()).claimAndLock(anyLong(), anyString(), anyString());
    }

    @Test
    void quoteFailureRechecksAResultCommittedDuringPreparation() {
        when(requests.find(1001, "same-key")).thenReturn(Optional.empty(), Optional.of(completed));
        when(pricing.quote(any())).thenThrow(new BizException(ErrorCode.PRICING_RULE_NOT_FOUND, "disabled"));
        var replay = service.publish(command);
        assertEquals(original, replay.quote());
        assertEquals(ErrandStatus.CANCELLED, replay.status());
        verifyNoInteractions(wallets);
    }

    @Test
    void changedPayloadIsRejectedBeforeCurrentPricingCanHideTheConflict() {
        when(requests.find(1001, "same-key")).thenReturn(Optional.of(
                new PublishRequestRepository.Claim("different-hash", 42L, null)));
        BizException error = assertThrows(BizException.class, () -> service.publish(command));
        assertEquals(ErrorCode.DUPLICATE_REQUEST, error.code());
        verifyNoInteractions(pricing, wallets, errands);
    }

    @Test
    void missingHistoricalTaskIsNotReportedAsPublished() {
        when(requests.find(1001, "same-key")).thenReturn(Optional.of(completed));
        when(errands.findById(42)).thenReturn(Optional.empty());
        BizException error = assertThrows(BizException.class, () -> service.publish(command));
        assertEquals(ErrorCode.ERRAND_NOT_FOUND, error.code());
        verifyNoInteractions(pricing, wallets);
    }
}
