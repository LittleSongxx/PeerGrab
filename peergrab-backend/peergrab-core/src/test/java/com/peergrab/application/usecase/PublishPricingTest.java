package com.peergrab.application.usecase;

import com.peergrab.application.usecase.pricing.QuoteErrandUseCase;
import com.peergrab.application.usecase.security.ActorRolePolicy;
import com.peergrab.domain.errand.model.Errand;
import com.peergrab.domain.errand.model.ErrandType;
import com.peergrab.domain.errand.ports.CacheEvictDelayPort;
import com.peergrab.domain.errand.ports.ErrandCachePort;
import com.peergrab.domain.errand.ports.ErrandRepository;
import com.peergrab.domain.errand.ports.PublishRequestRepository;
import com.peergrab.domain.grab.ports.GrabSlotPort;
import com.peergrab.domain.pricing.model.CampusBuilding;
import com.peergrab.domain.pricing.model.PricingRule;
import com.peergrab.domain.pricing.ports.CampusBuildingPort;
import com.peergrab.domain.pricing.ports.PricingRulePort;
import com.peergrab.domain.wallet.model.AccountType;
import com.peergrab.domain.wallet.model.EscrowOrder;
import com.peergrab.domain.wallet.model.WalletAccount;
import com.peergrab.domain.wallet.ports.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 报价发布路径：金额必须取服务端报价，客户端 rewardCents 被忽略；
 * 带楼栋的任务把位置/距离/规则/报价快照一起落库；legacy 路径保持原金额语义。
 */
class PublishPricingTest {

    private static final long PUBLISHER = 1001L;
    private static final long CAMPUS = 1L;
    private static final double LAT = 45.75;
    private static final double LNG = 126.68;

    private ErrandRepository errands;
    private PublishRequestRepository requests;
    private WalletRepository wallets;
    private GrabSlotPort slots;
    private ErrandCachePort cache;
    private PublishErrandUseCase useCase;

    @BeforeEach
    void setUp() {
        errands = mock(ErrandRepository.class);
        requests = mock(PublishRequestRepository.class);
        wallets = mock(WalletRepository.class);
        slots = mock(GrabSlotPort.class);
        cache = mock(ErrandCachePort.class);

        QuoteErrandUseCase quoteUseCase = new QuoteErrandUseCase(
                new CampusBuildingPort() {
                    private final Map<Long, CampusBuilding> byId = Map.of(
                            5101L, new CampusBuilding(5101L, CAMPUS, "图书馆", LAT, LNG, 6, true),
                            5102L, new CampusBuilding(5102L, CAMPUS, "1号教学楼", LAT, LNG, 5, true),
                            5104L, new CampusBuilding(5104L, CAMPUS, "停用楼", LAT, LNG, 3, false));

                    @Override
                    public List<CampusBuilding> listByCampus(long campusId) {
                        return List.copyOf(byId.values());
                    }

                    @Override
                    public Optional<CampusBuilding> findById(long buildingId) {
                        return Optional.ofNullable(byId.get(buildingId));
                    }
                },
                new PricingRulePort() {
                    @Override
                    public Optional<PricingRule> findActive(long campusId, ErrandType errandType) {
                        return campusId == CAMPUS && errandType == ErrandType.DELIVERY
                                ? Optional.of(new PricingRule(5201L, CAMPUS, ErrandType.DELIVERY,
                                        200, 100, 50, 200, 2000, true))
                                : Optional.empty();
                    }
                });
        useCase = new PublishErrandUseCase(errands, requests, wallets, slots,
                new SnowflakeIdGenerator(7), cache,
                new CacheEvictSupport(cache, mock(CacheEvictDelayPort.class), 500, false),
                quoteUseCase, mock(ActorRolePolicy.class));
    }

    private void stubWalletAndClaim() {
        when(requests.claimAndLock(eq(PUBLISHER), anyString(), anyString())).thenAnswer(
                invocation -> new PublishRequestRepository.Claim(invocation.getArgument(2), null));
        when(requests.complete(eq(PUBLISHER), anyString(), anyLong())).thenReturn(1);
        when(wallets.findByOwner(PUBLISHER, AccountType.USER))
                .thenReturn(Optional.of(new WalletAccount(1, PUBLISHER, AccountType.USER,
                        Money.ofCents(100_000), Money.ZERO, 0)));
        when(wallets.ensureAccount(anyLong(), eq(AccountType.ESCROW))).thenAnswer(invocation ->
                new WalletAccount(2, invocation.<Long>getArgument(0), AccountType.ESCROW,
                        Money.ZERO, Money.ZERO, 0));
        when(wallets.ensureAccount(anyLong(), eq(AccountType.COMMISSION))).thenAnswer(invocation ->
                new WalletAccount(3, invocation.<Long>getArgument(0), AccountType.COMMISSION,
                        Money.ZERO, Money.ZERO, 0));
        when(wallets.lockAccountsInOrder(any(long[].class))).thenAnswer(invocation -> {
            Map<Long, WalletAccount> locked = new LinkedHashMap<>();
            locked.put(1L, new WalletAccount(1, PUBLISHER, AccountType.USER,
                    Money.ofCents(100_000), Money.ZERO, 0));
            locked.put(2L, new WalletAccount(2, 0, AccountType.ESCROW, Money.ZERO, Money.ZERO, 0));
            return locked;
        });
        when(wallets.casDebit(eq(1L), any())).thenReturn(1);
        when(wallets.casCredit(eq(2L), any())).thenReturn(1);
        when(errands.casPublish(anyLong(), eq(0L))).thenReturn(1);
        when(cache.registerExisting(anyLong())).thenReturn(true);
    }

    private void inTransaction() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
    }

    private void endTransaction() {
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    @DisplayName("带楼栋发布：托管金额=服务端报价，客户端 rewardCents 被忽略，位置快照落库")
    void quoted_publish_uses_server_quote_and_persists_snapshot() {
        stubWalletAndClaim();
        inTransaction();
        try {
            ArgumentCaptor<Errand> errandCaptor = ArgumentCaptor.forClass(Errand.class);
            ArgumentCaptor<EscrowOrder> escrowCaptor = ArgumentCaptor.forClass(EscrowOrder.class);
            PublishErrandUseCase.Result result = useCase.publish(new PublishErrandUseCase.Command(
                    CAMPUS, PUBLISHER, ErrandType.DELIVERY, "带楼栋的任务",
                    9_999L, 1, "req-quote-1", 5101L, 5102L, 1, 2));

            // 200 起步 + 0 公里 + (2-1)*50 = 250；客户端 9999 被忽略
            assertEquals(250, result.frozenCents());
            assertNotNull(result.quote());
            assertEquals(250, result.quote().quote().feeCents());
            assertEquals(5101L, result.quote().pickupBuilding().id());
            assertEquals(5102L, result.quote().deliveryBuilding().id());

            verify(wallets).insertEscrow(escrowCaptor.capture());
            assertEquals(250, escrowCaptor.getValue().amount().cents(),
                    "托管单金额必须来自服务端报价");

            verify(errands).insert(errandCaptor.capture());
            Errand inserted = errandCaptor.getValue();
            assertEquals(250, inserted.reward().cents(), "任务悬赏=报价");
            assertEquals(5101L, inserted.pickupBuildingId());
            assertEquals(5102L, inserted.deliveryBuildingId());
            assertEquals(1, inserted.pickupFloor());
            assertEquals(2, inserted.deliveryFloor());
            assertEquals(0, inserted.distanceMeters());
            assertEquals(5201L, inserted.pricingRuleId());
            assertEquals(250L, inserted.quotedFeeCents());
            assertTrue(inserted.hasLocation());
        } finally {
            endTransaction();
        }
    }

    @Test
    @DisplayName("位置字段半套 → QUOTE_REQUIRED，且在 claim/扣款之前失败")
    void partial_location_fails_before_claim_and_debit() {
        BizException error = assertThrows(BizException.class, () -> useCase.publish(
                new PublishErrandUseCase.Command(CAMPUS, PUBLISHER, ErrandType.DELIVERY,
                        "半套位置", 500, 1, "req-partial", 5101L, null, 1, 1)));
        assertEquals(ErrorCode.QUOTE_REQUIRED, error.code());
        verifyNoInteractions(requests, wallets);
    }

    @Test
    @DisplayName("legacy 发布（无楼栋）继续使用客户端 rewardCents")
    void legacy_publish_keeps_client_amount() {
        stubWalletAndClaim();
        inTransaction();
        try {
            ArgumentCaptor<EscrowOrder> escrowCaptor = ArgumentCaptor.forClass(EscrowOrder.class);
            PublishErrandUseCase.Result result = useCase.publish(new PublishErrandUseCase.Command(
                    CAMPUS, PUBLISHER, ErrandType.DELIVERY, "legacy 任务", 300, 1, "req-legacy-1"));

            assertEquals(300, result.frozenCents());
            assertNull(result.quote());
            verify(wallets).insertEscrow(escrowCaptor.capture());
            assertEquals(300, escrowCaptor.getValue().amount().cents());
        } finally {
            endTransaction();
        }
    }
}
