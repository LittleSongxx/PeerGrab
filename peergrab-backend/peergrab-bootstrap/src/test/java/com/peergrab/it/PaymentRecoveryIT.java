package com.peergrab.it;

import com.peergrab.core.integration.payment.MockPaymentGatewayAdapter;
import com.peergrab.core.integration.payment.PaymentGateway;
import com.peergrab.core.integration.payment.PayoutGateway;
import com.peergrab.core.model.payment.WalletHold;
import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.core.repository.payment.PaymentRepository;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.core.service.trade.ApproveWithdrawService;
import com.peergrab.core.service.trade.ExpirePendingWithdrawService;
import com.peergrab.core.service.trade.RechargeService;
import com.peergrab.core.service.trade.RejectWithdrawService;
import com.peergrab.core.service.trade.RequestWithdrawService;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest
@EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class PaymentRecoveryIT {
    private static final long FIRST_USER = 66_003_101L;
    private static final long SECOND_USER = 66_003_102L;
    private static final long ADMIN = 9002L;

    @Autowired JdbcTemplate jdbc;
    @Autowired PaymentRepository orders;
    @Autowired WalletRepository wallets;
    @Autowired RechargeService recharge;
    @Autowired RequestWithdrawService withdraw;
    @Autowired ApproveWithdrawService approve;
    @Autowired RejectWithdrawService reject;
    @Autowired ExpirePendingWithdrawService expire;
    @MockitoSpyBean MockPaymentGatewayAdapter gateway;

    private long poolBalance;
    private long poolVersion;

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @BeforeEach
    void seedWallets() {
        var platform = wallets.findByOwner(0L, AccountType.PLATFORM).orElseThrow();
        poolBalance = platform.available().cents();
        poolVersion = platform.version();
        for (long user : new long[]{FIRST_USER, SECOND_USER}) {
            wallets.ensureUserAccount(user);
            jdbc.update("UPDATE wallet_account SET available = 500, frozen = 0 WHERE owner_id = ? AND owner_type = 'USER'", user);
        }
    }

    @AfterEach
    void cleanWalletsAndOrders() {
        jdbc.update("DELETE FROM wallet_ledger WHERE user_id IN (?, ?)", FIRST_USER, SECOND_USER);
        jdbc.update("DELETE FROM recharge_order WHERE user_id IN (?, ?)", FIRST_USER, SECOND_USER);
        jdbc.update("DELETE FROM wallet_hold WHERE user_id IN (?, ?)", FIRST_USER, SECOND_USER);
        jdbc.update("DELETE FROM withdraw_request WHERE user_id IN (?, ?)", FIRST_USER, SECOND_USER);
        jdbc.update("DELETE FROM wallet_account WHERE owner_id IN (?, ?) AND owner_type = 'USER'", FIRST_USER, SECOND_USER);
        jdbc.update("UPDATE wallet_account SET available = ?, version = ? WHERE owner_id = 0 AND owner_type = 'PLATFORM'",
                poolBalance, poolVersion);
    }

    @Test
    void concurrentRechargeMatchesAmountAndKeepsSameKeysIsolatedByUser() throws Exception {
        var inChannel = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            inChannel.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return call.callRealMethod();
        }).when(gateway).charge(any());

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> recharge.recharge(FIRST_USER, 300, "shared-key"));
            try {
                assertTrue(inChannel.await(5, TimeUnit.SECONDS));
                var pending = recharge.recharge(FIRST_USER, 300, "shared-key");
                assertEquals("PENDING", pending.status());
                assertCode(ErrorCode.REQUEST_CONFLICT, () -> recharge.recharge(FIRST_USER, 350, "shared-key"));
                assertCode(ErrorCode.INVALID_ARGUMENT, () -> recharge.recharge(FIRST_USER, 300, null));
                assertWallet(FIRST_USER, 500, 0);
                verify(gateway, times(1)).charge(any());
                release.countDown();
                var finished = first.get(5, TimeUnit.SECONDS);
                assertEquals(pending.orderId(), finished.orderId());
                assertEquals("SUCCEEDED", finished.status());
                var other = recharge.recharge(SECOND_USER, 300, "shared-key");
                assertNotEquals(other.orderId(), finished.orderId());
                assertEquals(finished, recharge.recharge(FIRST_USER, 300, "shared-key"));
                assertPosting(finished.bizNo(), 2);
                assertPosting(other.bizNo(), 2);
                assertWallet(FIRST_USER, 800, 0);
                assertWallet(SECOND_USER, 800, 0);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void lostRechargeReceiptResumesWithOriginalOrder() {
        doThrow(new IllegalStateException("mock channel reply lost")).doCallRealMethod()
                .when(gateway).charge(any(PaymentGateway.ChargeCommand.class));
        var pending = recharge.recharge(FIRST_USER, 200, "lost-receipt");
        assertEquals("PENDING", pending.status());
        assertPosting(pending.bizNo(), 0);
        assertFalse(orders.findDue(PaymentRepository.Work.RECHARGE, 1000).contains(pending.orderId()));
        forceDue("recharge_order", pending.orderId());
        assertTrue(orders.findDue(PaymentRepository.Work.RECHARGE, 1000).contains(pending.orderId()));
        recharge.recover(pending.orderId());
        recharge.recover(pending.orderId());

        var finished = recharge.recharge(FIRST_USER, 200, "lost-receipt");
        assertEquals(pending.orderId(), finished.orderId());
        assertEquals("MOCK-PAY-" + finished.orderId(), finished.channelTradeNo());
        assertWallet(FIRST_USER, 700, 0);
        assertPosting(finished.bizNo(), 2);
        verify(gateway, times(2)).charge(argThat(cmd -> cmd.orderId() == pending.orderId()));
    }

    @Test
    void concurrentWithdrawOnlyFreezesOnceAndRecoversUncertainPayout() throws Exception {
        var start = new CountDownLatch(1);
        RequestWithdrawService.Result order;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> { start.await(); return withdraw.request(FIRST_USER, 500, "same-withdraw"); });
            var retry = pool.submit(() -> { start.await(); return withdraw.request(FIRST_USER, 500, "same-withdraw"); });
            start.countDown();
            order = first.get(5, TimeUnit.SECONDS);
            assertEquals(order, retry.get(5, TimeUnit.SECONDS));
        }
        assertNotEquals(order.withdrawId(), withdraw.request(SECOND_USER, 150, "same-withdraw").withdrawId());
        assertCode(ErrorCode.REQUEST_CONFLICT, () -> withdraw.request(FIRST_USER, 400, "same-withdraw"));
        assertWallet(FIRST_USER, 0, 500);
        assertEquals("PAYING", approve.approve(ADMIN, order.withdrawId(), "ok").status());
        verify(gateway, never()).payout(any());
        assertCode(ErrorCode.WITHDRAW_NOT_PENDING, () -> reject.reject(ADMIN, order.withdrawId(), "late reject"));
        jdbc.update("UPDATE withdraw_request SET created_at = TIMESTAMPADD(DAY, -8, NOW(3)) WHERE id = ?", order.withdrawId());
        assertEquals(0, expire.expireOlderThan(7, 10));

        doThrow(new IllegalStateException("mock payout reply lost")).doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return call.callRealMethod();
        }).when(gateway).payout(any(PayoutGateway.PayoutCommand.class));
        long id = order.withdrawId();
        assertTrue(orders.findDue(PaymentRepository.Work.PAYOUT, 1000).contains(id));
        approve.recover(id);
        assertEquals("PAYING", approve.approve(ADMIN, id, "replay").status());
        assertPosting(order.bizNo(), 0);
        assertWallet(FIRST_USER, 0, 500);
        assertHold(id, WalletHold.Status.HELD);
        assertFalse(orders.findDue(PaymentRepository.Work.PAYOUT, 1000).contains(id));

        forceDue("withdraw_request", id);
        approve.recover(id);
        approve.recover(id);
        assertEquals("APPROVED", approve.approve(ADMIN, id, "replay").status());
        assertWallet(FIRST_USER, 0, 0);
        assertHold(id, WalletHold.Status.RELEASED);
        assertPosting(order.bizNo(), 2);
        assertEquals("MOCK-OUT-" + id, jdbc.queryForObject(
                "SELECT channel_trade_no FROM withdraw_request WHERE id = ?", String.class, id));
        verify(gateway, times(2)).payout(argThat(cmd -> cmd.withdrawId() == id));
    }

    @Test
    void definitivePayoutFailureReleasesHoldWithoutPosting() {
        doReturn(PayoutGateway.PayoutResult.failure("mock decline")).when(gateway).payout(any());
        var order = withdraw.request(FIRST_USER, 300, "declined");
        approve.approve(ADMIN, order.withdrawId(), "ok");
        approve.recover(order.withdrawId());
        approve.recover(order.withdrawId());
        assertEquals("FAILED", withdraw.request(FIRST_USER, 300, "declined").status());
        assertHold(order.withdrawId(), WalletHold.Status.REFUNDED);
        assertWallet(FIRST_USER, 500, 0);
        assertPosting(order.bizNo(), 0);
        verify(gateway, times(1)).payout(any());
    }

    private void assertWallet(long userId, long available, long frozen) {
        var wallet = wallets.findByOwner(userId, AccountType.USER).orElseThrow();
        assertEquals(available, wallet.available().cents());
        assertEquals(frozen, wallet.frozen().cents());
    }

    private void assertHold(long id, WalletHold.Status status) {
        assertEquals(status, orders.findHoldByRef(LedgerEntry.RefType.WITHDRAW, id).orElseThrow().status());
    }

    private void assertPosting(String bizNo, int expectedLegs) {
        assertEquals(expectedLegs, jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger WHERE biz_no = ?", Integer.class, bizNo));
        assertEquals(0L, jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN direction = 'DEBIT' THEN -amount ELSE amount END), 0) "
                + "FROM wallet_ledger WHERE biz_no = ?", Long.class, bizNo));
    }

    private static void assertCode(ErrorCode expected, Runnable request) {
        assertEquals(expected, assertThrows(BizException.class, request::run).code());
    }

    private void forceDue(String table, long id) {
        jdbc.update("UPDATE " + table + " SET next_attempt_at = NOW(3) WHERE id = ?", id);
    }
}
