package com.peergrab.core.service.trade;

import com.peergrab.core.model.payment.RechargeOrder;
import com.peergrab.core.model.payment.WalletHold;
import com.peergrab.core.model.payment.WithdrawRequest;
import com.peergrab.core.integration.payment.PaymentGateway;
import com.peergrab.core.repository.payment.PaymentRepository;
import com.peergrab.core.integration.payment.PayoutGateway;
import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.core.model.wallet.WalletAccount;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 充值/提现应用层用例：账务两腿、冻结解冻、幂等与状态 CAS。 */
class PaymentServicesTest {

    private static final long USER_ID = 2001L;
    private static final long USER_ACCOUNT = 20L;
    private static final long PLATFORM_ACCOUNT = 1000L;

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final WalletRepository wallets = mock(WalletRepository.class);
    private final PaymentGateway gateway = mock(PaymentGateway.class);
    private final PayoutGateway payout = mock(PayoutGateway.class);
    private final SnowflakeIdGenerator ids = new SnowflakeIdGenerator(1);
    private final CountingTxManager txManager = new CountingTxManager();
    private final TransactionTemplate tx = new TransactionTemplate(txManager);

    private RechargeService recharge;
    private RequestWithdrawService requestWithdraw;
    private ApproveWithdrawService approve;
    private RejectWithdrawService reject;
    private ExpirePendingWithdrawService expire;

    @BeforeEach
    void setUp() {
        var transactions = new TradeTransactions(tx, tx, tx, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        recharge = new RechargeService(gateway, payments, wallets, ids, transactions, 100, 100_000);
        requestWithdraw = new RequestWithdrawService(payments, wallets, ids, transactions, 100);
        approve = new ApproveWithdrawService(payments, wallets, payout, ids, transactions);
        reject = new RejectWithdrawService(payments, wallets, transactions);
        expire = new ExpirePendingWithdrawService(payments, wallets, transactions);
    }

    @Test
    @DisplayName("充值：借记 PLATFORM、贷记 USER，两腿共用 biz_no recharge:{orderId}")
    void rechargeDebitsPlatformCreditsUser() {
        WalletAccount platform = account(PLATFORM_ACCOUNT, 0L, AccountType.PLATFORM, 1_000_000, 0, 5);
        WalletAccount user = account(USER_ACCOUNT, USER_ID, AccountType.USER, 5_000, 0, 2);
        when(wallets.findByOwner(eq(0L), eq(AccountType.PLATFORM))).thenReturn(Optional.of(platform));
        when(wallets.findByOwner(eq(USER_ID), eq(AccountType.USER))).thenReturn(Optional.of(user));
        when(wallets.lockAccountsInOrder(any(long[].class)))
                .thenReturn(Map.of(platform.id(), platform, user.id(), user));
        when(wallets.ledgerExists(anyString())).thenReturn(false);
        when(wallets.casDebit(eq(PLATFORM_ACCOUNT), any())).thenReturn(1);
        when(wallets.casCredit(eq(USER_ACCOUNT), any())).thenReturn(1);
        when(gateway.charge(any())).thenReturn(PaymentGateway.ChargeResult.success("MOCK-PAY-OK"));
        AtomicReference<RechargeOrder> inserted = new AtomicReference<>();
        doAnswer(invocation -> {
            inserted.set(invocation.getArgument(0));
            return null;
        }).when(payments).insertRecharge(any(), eq("req-r1"));
        when(payments.findRechargeById(anyLong())).thenAnswer(invocation ->
                Optional.of(inserted.get().succeed("MOCK-PAY-OK", Instant.now())));
        when(payments.claim(eq(PaymentRepository.Work.RECHARGE), anyLong(), anyString())).thenReturn(true);
        when(payments.finishRecharge(anyLong(), anyString(), eq(RechargeOrder.Status.SUCCEEDED), anyString()))
                .thenReturn(true);

        RechargeService.Result result = recharge.recharge(USER_ID, 500, "req-r1");

        assertEquals("SUCCEEDED", result.status());
        assertEquals(500, result.amountCents());
        verify(payments).insertRecharge(any(), eq("req-r1"));
        verify(payments).finishRecharge(anyLong(), anyString(), eq(RechargeOrder.Status.SUCCEEDED), eq("MOCK-PAY-OK"));
        assertEquals(1, txManager.commits);
        assertEquals(0, txManager.rollbacks);

        ArgumentCaptor<LedgerEntry> entries = ArgumentCaptor.forClass(LedgerEntry.class);
        verify(wallets, times(2)).insertLedger(entries.capture());
        LedgerEntry debit = entries.getAllValues().get(0);
        LedgerEntry credit = entries.getAllValues().get(1);
        String expectedBizNo = "recharge:" + inserted.get().id();
        assertEquals(expectedBizNo, debit.bizNo());
        assertEquals(PLATFORM_ACCOUNT, debit.accountId());
        assertEquals(LedgerEntry.Direction.DEBIT, debit.direction());
        assertEquals(999_500, debit.balanceAfter().cents());
        assertEquals(LedgerEntry.RefType.RECHARGE, debit.refType());
        assertEquals(expectedBizNo, credit.bizNo());
        assertEquals(USER_ACCOUNT, credit.accountId());
        assertEquals(LedgerEntry.Direction.CREDIT, credit.direction());
        assertEquals(5_500, credit.balanceAfter().cents());
    }

    @Test
    @DisplayName("充值：同一 requestId 重放已完成订单，不重复调用渠道/不动账")
    void rechargeReplaysCompletedOrder() {
        RechargeOrder succeeded = RechargeOrder.pending(77L, "recharge-req:r2", USER_ID,
                Money.ofCents(300), "MOCK", Instant.now()).succeed("MOCK-PAY-77", Instant.now());
        when(payments.findRechargeByRequest(USER_ID, "r2")).thenReturn(Optional.of(succeeded));

        RechargeService.Result result = recharge.recharge(USER_ID, 300, "r2");

        assertEquals("SUCCEEDED", result.status());
        assertEquals(77L, result.orderId());
        verifyNoInteractions(gateway, wallets);
        assertEquals(0, txManager.commits + txManager.rollbacks);
    }

    @Test
    @DisplayName("充值：渠道失败 -> 订单 FAILED + PAYMENT_FAILED，不入账")
    void rechargeFailsWhenGatewayRejects() {
        when(gateway.charge(any())).thenReturn(PaymentGateway.ChargeResult.failure("mock declined"));
        WalletAccount platform = account(PLATFORM_ACCOUNT, 0L, AccountType.PLATFORM, 1_000_000, 0, 5);
        WalletAccount user = account(USER_ACCOUNT, USER_ID, AccountType.USER, 0, 0, 0);
        when(wallets.findByOwner(0L, AccountType.PLATFORM)).thenReturn(Optional.of(platform));
        when(wallets.findByOwner(USER_ID, AccountType.USER)).thenReturn(Optional.of(user));
        when(payments.claim(eq(PaymentRepository.Work.RECHARGE), anyLong(), anyString())).thenReturn(true);
        when(payments.finishRecharge(anyLong(), anyString(), eq(RechargeOrder.Status.FAILED), isNull()))
                .thenReturn(true);
        when(payments.findRechargeById(anyLong())).thenAnswer(call -> Optional.of(
                RechargeOrder.pending(call.getArgument(0), "recharge:failed", USER_ID,
                        Money.ofCents(500), "MOCK", Instant.now()).fail()));

        BizException ex = assertThrows(BizException.class,
                () -> recharge.recharge(USER_ID, 500, "failed"));
        assertEquals(ErrorCode.PAYMENT_FAILED, ex.code());
        verify(payments).finishRecharge(anyLong(), anyString(), eq(RechargeOrder.Status.FAILED), isNull());
        verify(wallets, never()).insertLedger(any());
        assertEquals(1, txManager.commits);
    }

    @Test
    @DisplayName("提现申请：可用余额 -> 冻结余额并写 HELD 记录，不写流水")
    void requestWithdrawFreezesBalanceAndCreatesHold() {
        WalletAccount user = account(USER_ACCOUNT, USER_ID, AccountType.USER, 1_000, 0, 2);
        when(wallets.findByOwner(eq(USER_ID), eq(AccountType.USER))).thenReturn(Optional.of(user));
        when(wallets.lockAccountsInOrder(any(long[].class))).thenReturn(Map.of(user.id(), user));
        when(wallets.casFreeze(eq(USER_ACCOUNT), any())).thenReturn(1);

        RequestWithdrawService.Result result = requestWithdraw.request(USER_ID, 300, "w-1");

        assertEquals("PENDING", result.status());
        verify(wallets).casFreeze(eq(USER_ACCOUNT), eq(Money.ofCents(300)));
        verify(wallets, never()).insertLedger(any());
        ArgumentCaptor<WithdrawRequest> requestCaptor = ArgumentCaptor.forClass(WithdrawRequest.class);
        verify(payments).insertWithdraw(requestCaptor.capture(), eq("w-1"));
        ArgumentCaptor<WalletHold> holdCaptor = ArgumentCaptor.forClass(WalletHold.class);
        verify(payments).insertHold(holdCaptor.capture());
        assertEquals(WithdrawRequest.Status.PENDING, requestCaptor.getValue().status());
        assertEquals(300, requestCaptor.getValue().amount().cents());
        assertEquals(WalletHold.Status.HELD, holdCaptor.getValue().status());
        assertEquals(requestCaptor.getValue().id(), holdCaptor.getValue().refId());
        assertEquals(1, txManager.commits);
    }

    @Test
    @DisplayName("提现申请：可用余额不足 -> WITHDRAW_INSUFFICIENT，不登记申请")
    void requestWithdrawRejectsInsufficientBalance() {
        WalletAccount user = account(USER_ACCOUNT, USER_ID, AccountType.USER, 50, 0, 2);
        when(wallets.findByOwner(eq(USER_ID), eq(AccountType.USER))).thenReturn(Optional.of(user));
        when(wallets.lockAccountsInOrder(any(long[].class))).thenReturn(Map.of(user.id(), user));
        when(wallets.casFreeze(eq(USER_ACCOUNT), any())).thenReturn(0);

        BizException ex = assertThrows(BizException.class,
                () -> requestWithdraw.request(USER_ID, 300, "insufficient"));
        assertEquals(ErrorCode.WITHDRAW_INSUFFICIENT, ex.code());
        verify(payments).insertWithdraw(any(), eq("insufficient"));
        verify(payments, never()).insertHold(any());
        assertEquals(1, txManager.rollbacks);
    }

    @Test
    @DisplayName("审核通过：frozen -> PLATFORM，两腿流水 + HELD -> RELEASED")
    void approveMovesFrozenToPlatform() {
        WithdrawRequest pending = WithdrawRequest.pending(300L, "withdraw:300", USER_ID,
                Money.ofCents(300), Instant.now());
        WalletHold hold = WalletHold.held(400L, "hold:withdraw:300", USER_ID,
                Money.ofCents(300), LedgerEntry.RefType.WITHDRAW, 300L, Instant.now());
        WalletAccount user = account(USER_ACCOUNT, USER_ID, AccountType.USER, 700, 300, 2);
        WalletAccount platform = account(PLATFORM_ACCOUNT, 0L, AccountType.PLATFORM, 1_000_000, 0, 5);
        WithdrawRequest paying = new WithdrawRequest(300L, "withdraw:300", USER_ID, Money.ofCents(300),
                WithdrawRequest.Status.PAYING, 9002L, "ok", Instant.now(), Instant.now());
        when(payments.findWithdrawById(300L)).thenReturn(Optional.of(pending), Optional.of(paying));
        when(payments.claim(eq(PaymentRepository.Work.PAYOUT), eq(300L), anyString())).thenReturn(true);
        when(payments.finishPayout(eq(300L), anyString(), eq(WithdrawRequest.Status.APPROVED),
                eq("MOCK-OUT-300"))).thenReturn(true);
        when(payments.findHoldByRef(LedgerEntry.RefType.WITHDRAW, 300L)).thenReturn(Optional.of(hold));
        when(payout.payout(any())).thenReturn(PayoutGateway.PayoutResult.success("MOCK-OUT-300"));
        when(wallets.findByOwner(eq(USER_ID), eq(AccountType.USER))).thenReturn(Optional.of(user));
        when(wallets.findByOwner(eq(0L), eq(AccountType.PLATFORM))).thenReturn(Optional.of(platform));
        when(wallets.lockAccountsInOrder(any(long[].class)))
                .thenReturn(Map.of(user.id(), user, platform.id(), platform));
        when(payments.beginPayout(300L, 9002L, "ok")).thenReturn(true);
        when(wallets.casSettleHold(eq(USER_ACCOUNT), any())).thenReturn(1);
        when(wallets.casCredit(eq(PLATFORM_ACCOUNT), any())).thenReturn(1);
        when(payments.casHoldStatus(400L, WalletHold.Status.HELD, WalletHold.Status.RELEASED)).thenReturn(true);

        ApproveWithdrawService.Result result = approve.approve(9002L, 300L, "ok");

        assertEquals("PAYING", result.status());
        verifyNoInteractions(payout);
        assertEquals(1, txManager.commits);
        approve.recover(300L);
        assertEquals(2, txManager.commits);
        ArgumentCaptor<LedgerEntry> entries = ArgumentCaptor.forClass(LedgerEntry.class);
        verify(wallets, times(2)).insertLedger(entries.capture());
        LedgerEntry userLeg = entries.getAllValues().get(0);
        LedgerEntry platformLeg = entries.getAllValues().get(1);
        assertEquals("withdraw:300", userLeg.bizNo());
        assertEquals(USER_ACCOUNT, userLeg.accountId());
        assertEquals(LedgerEntry.Direction.DEBIT, userLeg.direction());
        assertEquals(700, userLeg.balanceAfter().cents(), "总额 700+300-300=700");
        assertEquals(3, userLeg.accountVersion());
        assertEquals(PLATFORM_ACCOUNT, platformLeg.accountId());
        assertEquals(LedgerEntry.Direction.CREDIT, platformLeg.direction());
        assertEquals(1_000_300, platformLeg.balanceAfter().cents());
        assertEquals(6, platformLeg.accountVersion());
    }

    @Test
    @DisplayName("审核通过：已通过的重复审批幂等返回，不再出款/动钱")
    void approveIsIdempotentOnceApproved() {
        WithdrawRequest approved = WithdrawRequest.pending(301L, "withdraw:301", USER_ID,
                Money.ofCents(300), Instant.now()).approve(9002L, "ok", Instant.now());
        when(payments.findWithdrawById(301L)).thenReturn(Optional.of(approved));

        assertEquals("APPROVED", approve.approve(9002L, 301L, "again").status());
        verifyNoInteractions(payout);
        verify(wallets, never()).insertLedger(any());
        assertEquals(0, txManager.commits + txManager.rollbacks);
    }

    @Test
    @DisplayName("审核拒绝：frozen 解冻回 available，HELD -> REFUNDED，不动流水")
    void rejectUnfreezesBalance() {
        WithdrawRequest pending = WithdrawRequest.pending(302L, "withdraw:302", USER_ID,
                Money.ofCents(300), Instant.now());
        WalletHold hold = WalletHold.held(402L, "hold:withdraw:302", USER_ID,
                Money.ofCents(300), LedgerEntry.RefType.WITHDRAW, 302L, Instant.now());
        WalletAccount user = account(USER_ACCOUNT, USER_ID, AccountType.USER, 700, 300, 2);
        when(payments.findWithdrawById(302L)).thenReturn(Optional.of(pending));
        when(payments.findHoldByRef(LedgerEntry.RefType.WITHDRAW, 302L)).thenReturn(Optional.of(hold));
        when(wallets.findByOwner(eq(USER_ID), eq(AccountType.USER))).thenReturn(Optional.of(user));
        when(wallets.lockAccountsInOrder(any(long[].class))).thenReturn(Map.of(user.id(), user));
        when(payments.casWithdrawStatus(302L, WithdrawRequest.Status.PENDING,
                WithdrawRequest.Status.REJECTED, 9002L, "bad")).thenReturn(true);
        when(wallets.casUnfreeze(eq(USER_ACCOUNT), any())).thenReturn(1);
        when(payments.casHoldStatus(402L, WalletHold.Status.HELD, WalletHold.Status.REFUNDED)).thenReturn(true);

        assertEquals("REJECTED", reject.reject(9002L, 302L, "bad").status());
        verify(wallets).casUnfreeze(eq(USER_ACCOUNT), eq(Money.ofCents(300)));
        verify(wallets, never()).insertLedger(any());
        verify(payments).casHoldStatus(402L, WalletHold.Status.HELD, WalletHold.Status.REFUNDED);
    }

    @Test
    @DisplayName("超时未审核提现：取消并解冻，单条失败不影响其它申请")
    void expirePendingWithdrawsCancelsAndUnfreezes() {
        WithdrawRequest pending = WithdrawRequest.pending(303L, "withdraw:303", USER_ID,
                Money.ofCents(300), Instant.now().minusSeconds(10 * 24 * 3600));
        WalletHold hold = WalletHold.held(403L, "hold:withdraw:303", USER_ID,
                Money.ofCents(300), LedgerEntry.RefType.WITHDRAW, 303L, Instant.now());
        WalletAccount user = account(USER_ACCOUNT, USER_ID, AccountType.USER, 700, 300, 2);
        when(payments.listPendingCreatedBefore(any(), eq(10))).thenReturn(List.of(pending));
        when(payments.casWithdrawStatus(303L, WithdrawRequest.Status.PENDING,
                WithdrawRequest.Status.CANCELLED, null, "超时未审核自动取消并解冻")).thenReturn(true);
        when(wallets.findByOwner(eq(USER_ID), eq(AccountType.USER))).thenReturn(Optional.of(user));
        when(wallets.lockAccountsInOrder(any(long[].class))).thenReturn(Map.of(user.id(), user));
        when(wallets.casUnfreeze(eq(USER_ACCOUNT), any())).thenReturn(1);
        when(payments.findHoldByRef(LedgerEntry.RefType.WITHDRAW, 303L)).thenReturn(Optional.of(hold));
        when(payments.casHoldStatus(403L, WalletHold.Status.HELD, WalletHold.Status.REFUNDED)).thenReturn(true);

        assertEquals(1, expire.expireOlderThan(7, 10));
        verify(wallets).casUnfreeze(eq(USER_ACCOUNT), eq(Money.ofCents(300)));
    }

    private static WalletAccount account(long id, long ownerId, AccountType type,
                                         long available, long frozen, long version) {
        return new WalletAccount(id, ownerId, type, Money.ofCents(available),
                Money.ofCents(frozen), version);
    }

    /** 与 FundWorkflowServiceTest 相同的计数事务管理器：真实执行回调，只统计提交/回滚。 */
    private static final class CountingTxManager
            implements org.springframework.transaction.PlatformTransactionManager {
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
