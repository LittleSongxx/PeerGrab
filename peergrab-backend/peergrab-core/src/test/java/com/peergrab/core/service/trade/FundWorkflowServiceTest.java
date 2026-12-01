package com.peergrab.core.service.trade;

import com.peergrab.shared.Result;

import com.peergrab.core.integration.ranking.CreditRankingStore;
import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.model.credit.CreditEvent;
import com.peergrab.core.model.errand.ArbitrationFavor;
import com.peergrab.core.model.dispute.DisputeCase;
import com.peergrab.core.repository.dispute.DisputeRepository;
import com.peergrab.core.service.security.ActorRolePolicy;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.EscrowOrder;
import com.peergrab.core.model.wallet.WalletAccount;
import com.peergrab.core.repository.wallet.FundAuditRepository;
import com.peergrab.core.repository.wallet.FundEventOutboxWriter;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.Map;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 结算/退款/仲裁资金工作流的应用层单测。
 *
 * <p>账户拓扑按“每任务独立账户”建模：ESCROW/COMMISSION 账户的 owner 是 errandId，
 * USER 账户的 owner 是用户 ID。服务层按 errandId 查系统账户，测试桩也按 ref 动态生成
 * 账户，不再依赖固定的 -1/-2 系统户。</p>
 */
class FundWorkflowServiceTest {

    private static final long PUBLISHER = 1001L;
    private static final long RUNNER = 2001L;
    private static final long SECOND_RUNNER = 2002L;
    private static final long ESCROW_ACCOUNT_BASE = 10_000L;
    private static final long COMMISSION_ACCOUNT_BASE = 20_000L;
    private static final long PUBLISHER_ACCOUNT = 20L;
    private static final long RUNNER_ACCOUNT = 30L;
    private static final long SECOND_RUNNER_ACCOUNT = 31L;

    private final ErrandRepository errands = mock(ErrandRepository.class);
    private final WalletRepository wallets = mock(WalletRepository.class);
    private final ArbitrationRecordStep records = mock(ArbitrationRecordStep.class);
    private final FundAuditRepository audits = mock(FundAuditRepository.class);
    private final FundEventOutboxWriter events = mock(FundEventOutboxWriter.class);
    private final CacheEvictSupport cache = mock(CacheEvictSupport.class);
    private final CreditRepository credits = mock(CreditRepository.class);
    private final CreditRankingStore ranking = mock(CreditRankingStore.class);
    private final RealtimeNotifier notifier = mock(RealtimeNotifier.class);
    private final CountingTxManager txManager = new CountingTxManager();
    private final TransactionTemplate tx = new TransactionTemplate(txManager);
    private final SnowflakeIdGenerator ids = new SnowflakeIdGenerator(1);

    private SettleErrandService settle;
    private RefundErrandService refund;

    @BeforeEach
    void setUp() {
        var transactions = new TradeTransactions(tx, tx, tx, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        settle = new SettleErrandService(errands, wallets, audits, events, ids,
                cache, credits, ranking, transactions, notifier, 0.05);
        refund = new RefundErrandService(errands, wallets, audits, events, ids,
                cache, transactions, notifier, credits, new ActorRolePolicy(9001), records);
    }

    @Test
    void publishedTaskCannotReleaseEscrow() {
        when(errands.findById(41)).thenReturn(Optional.of(errand(41, ErrandStatus.PUBLISHED)));

        BizException ex = assertThrows(BizException.class, () -> settle.settle(41, 1001));

        assertEquals(ErrorCode.ILLEGAL_STATE_TRANSITION, ex.code());
        verifyNoInteractions(wallets, events);
        assertEquals(0, txManager.commits + txManager.rollbacks);
    }

    @Test
    void runnerCannotSettleEvenWhenDelivered() {
        when(errands.findById(42)).thenReturn(Optional.of(errand(42, ErrandStatus.DELIVERED)));

        BizException ex = assertThrows(BizException.class, () -> settle.settle(42, 2001));

        assertEquals(ErrorCode.NOT_PUBLISHER, ex.code());
        verifyNoInteractions(wallets, events);
    }

    @Test
    void failedErrandCasDoesNotTouchEscrow() {
        when(errands.findById(43)).thenReturn(Optional.of(errand(43, ErrandStatus.DELIVERED)));
        when(wallets.findEscrowByErrandId(1, 43)).thenReturn(Optional.of(escrow(43)));
        when(errands.casSettle(43, 3)).thenReturn(0);

        assertEquals(SettleErrandService.Result.CONFLICT, settle.settle(43, 1001));

        assertEquals(0, txManager.commits);
        assertEquals(1, txManager.rollbacks);
        verify(wallets, never()).casEscrowStatus(anyLong(), anyLong(), any(), any());
        verify(wallets, never()).casDebit(anyLong(), any());
        verifyNoInteractions(events);
    }

    @Test
    void failedEscrowCasRollsBackEarlierErrandCas() {
        when(errands.findById(50)).thenReturn(Optional.of(errand(50, ErrandStatus.DELIVERED)));
        when(wallets.findEscrowByErrandId(1, 50)).thenReturn(Optional.of(escrow(50)));
        when(errands.casSettle(50, 3)).thenReturn(1);
        when(wallets.casEscrowStatus(eq(1L), eq(50L), any(), any())).thenReturn(0);

        assertEquals(SettleErrandService.Result.CONFLICT, settle.settle(50, 1001));

        assertEquals(0, txManager.commits);
        assertEquals(1, txManager.rollbacks);
        verify(errands, never()).appendStatusLog(anyLong(), any(), any(), anyInt(), anyLong());
        verifyNoInteractions(events);
    }

    @Test
    void failedEscrowDebitRollsBackSettlement() {
        when(errands.findById(44)).thenReturn(Optional.of(errand(44, ErrandStatus.DELIVERED)));
        when(wallets.findEscrowByErrandId(1, 44)).thenReturn(Optional.of(escrow(44)));
        when(wallets.casEscrowStatus(eq(1L), eq(44L), any(), any())).thenReturn(1);
        when(errands.casSettle(44, 3)).thenReturn(1);
        stubAccounts();
        when(wallets.casDebit(escrowAccountId(44), Money.ofCents(1000))).thenReturn(0);

        BizException ex = assertThrows(BizException.class, () -> settle.settle(44, 1001));

        assertEquals(ErrorCode.INSUFFICIENT_BALANCE, ex.code());
        assertEquals(1, txManager.rollbacks);
        verify(wallets, never()).insertLedger(any());
    }

    @Test
    void committedSettlementSharesOneCreditSnapshotBetweenRankingAndNotification() {
        when(errands.findById(55)).thenReturn(Optional.of(errand(55, ErrandStatus.DELIVERED)));
        when(wallets.findEscrowByErrandId(1, 55)).thenReturn(Optional.of(escrow(55)));
        when(errands.casSettle(55, 3)).thenReturn(1);
        when(wallets.casEscrowStatus(eq(1L), eq(55L), any(), any())).thenReturn(1);
        stubAccounts();
        when(wallets.casDebit(escrowAccountId(55), Money.ofCents(1000))).thenReturn(1);
        when(wallets.casCredit(RUNNER_ACCOUNT, Money.ofCents(950))).thenReturn(1);
        when(wallets.casCredit(commissionAccountId(55), Money.ofCents(50))).thenReturn(1);
        when(credits.scoreOf(2001)).thenReturn(62, 64);

        assertEquals(SettleErrandService.Result.SETTLED, settle.settle(55, 1001));

        assertEquals(1, txManager.commits);
        verify(credits).applyEvent(any(CreditEvent.class));
        verify(credits, times(1)).scoreOf(2001);
        verify(ranking).update(1, 2001, 62);
        verify(notifier).creditChanged(2001, 62, 2, "完成结算");
    }

    @Test
    void autoSettlementBatchCommitsAllTransfersWithOneWalletBatch() {
        Errand first = errand(56, ErrandStatus.DELIVERED);
        Errand second = Errand.rehydrate(57, 1, 1001, ErrandType.DELIVERY,
                "task", Money.ofCents(1000), 1, 2002L, ErrandStatus.DELIVERED,
                1, 0, 3, null);
        when(wallets.findEscrowByErrandId(1, 56)).thenReturn(Optional.of(escrow(56)));
        when(wallets.findEscrowByErrandId(1, 57)).thenReturn(Optional.of(escrow(57)));
        when(errands.casAutoSettle(56, 3)).thenReturn(1);
        when(errands.casAutoSettle(57, 3)).thenReturn(1);
        when(wallets.casEscrowStatus(eq(1L), anyLong(), any(), any())).thenReturn(1);
        // 每单一对独立系统账户：56 -> (escrow 10056, commission 20056)，57 同理。
        stubAccounts();

        SettleErrandService.BatchResult result = settle.settleAutoBatch(List.of(first, second));

        assertEquals(new SettleErrandService.BatchResult(2, 0), result);
        assertEquals(1, txManager.commits);
        assertEquals(0, txManager.rollbacks);
        verify(wallets).applyAccountUpdates(anyList());
        verify(wallets).insertLedgerBatch(anyList());
        verify(events, times(2)).append(any());
        verify(wallets, never()).casDebit(anyLong(), any());
        verify(wallets, never()).casCredit(anyLong(), any());
    }

    @Test
    void autoSettlementBatchRollsBackWholePageOnEscrowRace() {
        Errand first = errand(58, ErrandStatus.DELIVERED);
        Errand second = Errand.rehydrate(59, 1, 1001, ErrandType.DELIVERY,
                "task", Money.ofCents(1000), 1, 2002L, ErrandStatus.DELIVERED,
                1, 0, 3, null);
        when(wallets.findEscrowByErrandId(1, 58)).thenReturn(Optional.of(escrow(58)));
        when(wallets.findEscrowByErrandId(1, 59)).thenReturn(Optional.of(escrow(59)));
        when(errands.casAutoSettle(58, 3)).thenReturn(1);
        when(errands.casAutoSettle(59, 3)).thenReturn(1);
        when(wallets.casEscrowStatus(1, 58, EscrowOrder.EscrowStatus.HELD,
                EscrowOrder.EscrowStatus.RELEASED)).thenReturn(1);
        when(wallets.casEscrowStatus(1, 59, EscrowOrder.EscrowStatus.HELD,
                EscrowOrder.EscrowStatus.RELEASED)).thenReturn(0);

        assertThrows(RuntimeException.class, () -> settle.settleAutoBatch(List.of(first, second)));

        assertEquals(0, txManager.commits);
        assertEquals(1, txManager.rollbacks);
        verify(wallets, never()).applyAccountUpdates(anyList());
        verify(wallets, never()).insertLedgerBatch(anyList());
        verifyNoInteractions(events);
    }

    @Test
    void failedOutboxInsertRollsBackRefundTransaction() {
        when(errands.findById(45)).thenReturn(Optional.of(errand(45, ErrandStatus.PUBLISHED)));
        when(wallets.findEscrowByErrandId(1, 45)).thenReturn(Optional.of(escrow(45)));
        when(errands.casCancel(45, 3)).thenReturn(1);
        when(wallets.casEscrowStatus(eq(1L), eq(45L), any(), any())).thenReturn(1);
        stubAccounts();
        when(wallets.casDebit(escrowAccountId(45), Money.ofCents(1000))).thenReturn(1);
        when(wallets.casCredit(PUBLISHER_ACCOUNT, Money.ofCents(1000))).thenReturn(1);
        doThrow(new IllegalStateException("outbox insert failed"))
                .when(events).append(any());

        assertThrows(IllegalStateException.class, () -> refund.cancelAndRefund(45, 1001));

        verify(errands).casCancel(45, 3);
        verify(events).append(any());
        assertEquals(0, txManager.commits);
        assertEquals(1, txManager.rollbacks);
    }

    @Test
    void failedEscrowCasRollsBackCancellation() {
        when(errands.findById(46)).thenReturn(Optional.of(errand(46, ErrandStatus.PUBLISHED)));
        when(wallets.findEscrowByErrandId(1, 46)).thenReturn(Optional.of(escrow(46)));
        when(errands.casCancel(46, 3)).thenReturn(1);
        when(wallets.casEscrowStatus(eq(1L), eq(46L), any(), any())).thenReturn(0);

        assertEquals(RefundErrandService.Result.CONFLICT, refund.cancelAndRefund(46, 1001));

        assertEquals(0, txManager.commits);
        assertEquals(1, txManager.rollbacks);
        verify(errands, never()).appendStatusLog(anyLong(), any(), any(), anyInt(), anyLong());
    }

    @Test
    void successfulCancellationCommitsTaskAndFundsTogether() {
        when(errands.findById(47)).thenReturn(Optional.of(errand(47, ErrandStatus.PUBLISHED)));
        when(wallets.findEscrowByErrandId(1, 47)).thenReturn(Optional.of(escrow(47)));
        when(errands.casCancel(47, 3)).thenReturn(1);
        when(wallets.casEscrowStatus(eq(1L), eq(47L), any(), any())).thenReturn(1);
        stubAccounts();
        when(wallets.casDebit(escrowAccountId(47), Money.ofCents(1000))).thenReturn(1);
        when(wallets.casCredit(PUBLISHER_ACCOUNT, Money.ofCents(1000))).thenReturn(1);

        assertEquals(RefundErrandService.Result.REFUNDED, refund.cancelAndRefund(47, 1001));

        assertEquals(1, txManager.commits);
        assertEquals(0, txManager.rollbacks);
        verify(errands).appendStatusLog(47, ErrandStatus.PUBLISHED, ErrandStatus.CANCELLED, 0, 1001);
        verify(wallets, times(2)).insertLedger(any());
        verify(events).append(any());
    }

    @Test
    void arbitrationRefundWritesCreditEventInsideFundsTransaction() {
        when(wallets.findEscrowByErrandId(1, 51)).thenReturn(Optional.of(escrow(51)));
        when(errands.casRefundFromDispute(51, 3)).thenReturn(1);
        when(wallets.casEscrowStatus(eq(1L), eq(51L), any(), any())).thenReturn(1);
        stubAccounts();
        when(wallets.casDebit(escrowAccountId(51), Money.ofCents(1000))).thenReturn(1);
        when(wallets.casCredit(PUBLISHER_ACCOUNT, Money.ofCents(1000))).thenReturn(1);

        assertEquals(RefundErrandService.Result.REFUNDED, refund.arbitrateRefund(dispute(51), errand(51, ErrandStatus.DISPUTED), 9001, "refund"));

        assertEquals(1, txManager.commits);
        verify(errands).appendStatusLog(51, ErrandStatus.DISPUTED, ErrandStatus.REFUNDED, 0, 9001);
        verify(credits).applyEvent(any(CreditEvent.class));
    }

    @Test
    void failedCreditEventRollsBackArbitrationRefund() {
        when(wallets.findEscrowByErrandId(1, 52)).thenReturn(Optional.of(escrow(52)));
        when(errands.casRefundFromDispute(52, 3)).thenReturn(1);
        when(wallets.casEscrowStatus(eq(1L), eq(52L), any(), any())).thenReturn(1);
        stubAccounts();
        when(wallets.casDebit(escrowAccountId(52), Money.ofCents(1000))).thenReturn(1);
        when(wallets.casCredit(PUBLISHER_ACCOUNT, Money.ofCents(1000))).thenReturn(1);
        when(credits.applyEvent(any())).thenThrow(new IllegalStateException("credit db unavailable"));

        assertThrows(IllegalStateException.class, () -> refund.arbitrateRefund(dispute(52), errand(52, ErrandStatus.DISPUTED), 9001, null));

        assertEquals(0, txManager.commits);
        assertEquals(1, txManager.rollbacks);
        verifyNoInteractions(events);
    }

    @Test
    void arbitrateRequiresConfiguredArbitratorBeforeReadingTask() {
        ArbitrateErrandService arbitrate = new ArbitrateErrandService(errands, wallets,
                refund, mock(ArbitrateSettleStep.class), cache, credits, notifier,
                new ActorRolePolicy(9001), mock(DisputeRepository.class), records);

        BizException ex = assertThrows(BizException.class,
                () -> arbitrate.arbitrate(48, ArbitrationFavor.RUNNER, 1001));

        assertEquals(ErrorCode.UNAUTHORIZED, ex.code());
        verifyNoInteractions(errands);
    }

    @Test
    void arbitrationEventReportsActualRunnerNetAndCommission() {
        var step = new ArbitrateSettleStep(errands, wallets, ids, credits, events, records, audits, 0.05);
        when(errands.casSettleFromDispute(54, 3)).thenReturn(1);
        when(wallets.casEscrowStatus(eq(1L), eq(54L), any(), any())).thenReturn(1);
        stubAccounts();
        when(wallets.casDebit(escrowAccountId(54), Money.ofCents(1000))).thenReturn(1);
        when(wallets.casCredit(RUNNER_ACCOUNT, Money.ofCents(950))).thenReturn(1);
        when(wallets.casCredit(commissionAccountId(54), Money.ofCents(50))).thenReturn(1);

        assertTrue(step.settleFromDispute(errand(54, ErrandStatus.DISPUTED),
                escrow(54), dispute(54), 9001, "settle"));

        var event = ArgumentCaptor.forClass(FundEventOutboxWriter.FundEvent.class);
        verify(events).append(event.capture());
        assertEquals(950, event.getValue().amountCents());
        assertEquals(50, event.getValue().commissionCents());
    }

    @Test
    void refundBranchCannotBeInvokedDirectlyByNonArbitrator() {
        BizException ex = assertThrows(BizException.class,
                () -> refund.arbitrateRefund(dispute(49), errand(49, ErrandStatus.DISPUTED), 1001, null));

        assertEquals(ErrorCode.UNAUTHORIZED, ex.code());
        verifyNoInteractions(errands);
    }

    @Test
    void terminalTaskWithHeldEscrowIsNotReportedAsRefunded() {
        when(errands.findById(53)).thenReturn(Optional.of(errand(53, ErrandStatus.CANCELLED)));
        when(wallets.findEscrowByErrandId(1, 53)).thenReturn(Optional.of(escrow(53)));

        assertEquals(RefundErrandService.Result.CONFLICT, refund.cancelAndRefund(53, 1001));

        verifyNoInteractions(events);
    }

    /**
     * 每单系统账户桩：ESCROW/COMMISSION 账户按 ref.ownerId（即 errandId）动态生成，
     * USER 账户按用户 ID 生成。资金用例的账户查询全部从这份桩取数。
     */
    private static DisputeCase dispute(long errandId) {
        return new DisputeCase(errandId + 100, errandId, 1, 1001, "争议",
                DisputeCase.Status.OPEN, Instant.now(), Instant.now());
    }

    private void stubAccounts() {
        when(wallets.findByOwners(anyList())).thenAnswer(invocation -> {
            List<WalletRepository.OwnerRef> refs = invocation.getArgument(0);
            Map<WalletRepository.OwnerRef, WalletAccount> accounts = new LinkedHashMap<>();
            for (WalletRepository.OwnerRef ref : refs) {
                accounts.put(ref, accountFor(ref));
            }
            return accounts;
        });
        when(wallets.findByOwner(anyLong(), any(AccountType.class))).thenAnswer(invocation ->
                Optional.of(accountFor(new WalletRepository.OwnerRef(
                        invocation.getArgument(0), invocation.getArgument(1)))));
        when(wallets.lockAccountsInOrder(any(long[].class))).thenAnswer(invocation -> {
            // vararg long... 在 Mockito 调用点被展开成多个 Long 实参，逐个还原账户 ID。
            Map<Long, WalletAccount> locked = new LinkedHashMap<>();
            for (Object raw : invocation.getArguments()) {
                long accountId = ((Number) raw).longValue();
                locked.put(accountId, lockedAccount(accountId));
            }
            return locked;
        });
    }

    /** 每单托管户 ID：errandId + 10_000，便于断言具体是哪一单的账户。 */
    private static long escrowAccountId(long errandId) {
        return ESCROW_ACCOUNT_BASE + errandId;
    }

    /** 每单佣金户 ID：errandId + 20_000。 */
    private static long commissionAccountId(long errandId) {
        return COMMISSION_ACCOUNT_BASE + errandId;
    }

    private static WalletAccount accountFor(WalletRepository.OwnerRef ref) {
        return switch (ref.type()) {
            case ESCROW -> account(escrowAccountId(ref.ownerId()), ref.ownerId(),
                    AccountType.ESCROW, 1_000);
            case COMMISSION -> account(commissionAccountId(ref.ownerId()), ref.ownerId(),
                    AccountType.COMMISSION, 0);
            // Phase 6 新增的平台运营户（V6 seed id=1000）：资金工作流测试不直接使用它。
            case PLATFORM -> account(1000L, ref.ownerId(), AccountType.PLATFORM, 0);
            case USER -> {
                if (ref.ownerId() == PUBLISHER) {
                    yield account(PUBLISHER_ACCOUNT, PUBLISHER, AccountType.USER, 0);
                }
                if (ref.ownerId() == SECOND_RUNNER) {
                    yield account(SECOND_RUNNER_ACCOUNT, SECOND_RUNNER, AccountType.USER, 0);
                }
                yield account(RUNNER_ACCOUNT, ref.ownerId(), AccountType.USER, 0);
            }
        };
    }

    private static WalletAccount lockedAccount(long accountId) {
        if (accountId >= COMMISSION_ACCOUNT_BASE) {
            return account(accountId, accountId - COMMISSION_ACCOUNT_BASE,
                    AccountType.COMMISSION, 0);
        }
        if (accountId >= ESCROW_ACCOUNT_BASE) {
            return account(accountId, accountId - ESCROW_ACCOUNT_BASE, AccountType.ESCROW, 1_000);
        }
        if (accountId == PUBLISHER_ACCOUNT) {
            return account(PUBLISHER_ACCOUNT, PUBLISHER, AccountType.USER, 0);
        }
        if (accountId == RUNNER_ACCOUNT) {
            return account(RUNNER_ACCOUNT, RUNNER, AccountType.USER, 0);
        }
        if (accountId == SECOND_RUNNER_ACCOUNT) {
            return account(SECOND_RUNNER_ACCOUNT, SECOND_RUNNER, AccountType.USER, 0);
        }
        throw new IllegalArgumentException("unexpected account id " + accountId);
    }

    private static WalletAccount account(long id, long ownerId, AccountType type, long available) {
        return new WalletAccount(id, ownerId, type, Money.ofCents(available), Money.ZERO, 0);
    }

    private static EscrowOrder escrow(long errandId) {
        return EscrowOrder.held(100 + errandId, 1, errandId, 1001, Money.ofCents(1000));
    }

    private static Errand errand(long id, ErrandStatus status) {
        Long runner = status == ErrandStatus.PUBLISHED ? null : 2001L;
        return Errand.rehydrate(id, 1, 1001, ErrandType.DELIVERY,
                "task", Money.ofCents(1000), 1, runner, status, runner == null ? 0 : 1,
                0, 3, null);
    }

    private static final class CountingTxManager implements PlatformTransactionManager {
        int commits;
        int rollbacks;

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
            if (status.isRollbackOnly()) rollbacks++;
            else commits++;
        }

        @Override
        public void rollback(TransactionStatus status) {
            rollbacks++;
        }
    }
}
