package com.peergrab.domain.payment;

import com.peergrab.domain.payment.model.RechargeOrder;
import com.peergrab.domain.payment.model.WalletHold;
import com.peergrab.domain.payment.model.WithdrawRequest;
import com.peergrab.domain.wallet.model.LedgerEntry;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** 支付/提现领域模型的金额与状态机约束。 */
class PaymentModelTest {

    private static final Instant NOW = Instant.parse("2026-11-06T00:00:00Z");

    @Test
    @DisplayName("充值单只能 PENDING -> SUCCEEDED/FAILED，重复推进被拒绝")
    void rechargeStatusMachine() {
        RechargeOrder pending = RechargeOrder.pending(1L, "recharge:1", 2001L,
                Money.ofCents(500), "MOCK", NOW);
        RechargeOrder succeeded = pending.succeed("MOCK-PAY-1", NOW.plusSeconds(1));
        assertEquals(RechargeOrder.Status.SUCCEEDED, succeeded.status());
        assertEquals("MOCK-PAY-1", succeeded.channelTradeNo());
        assertTrue(succeeded.succeeded());

        BizException twice = assertThrows(BizException.class,
                () -> succeeded.succeed("again", NOW));
        assertEquals(ErrorCode.PAYMENT_FAILED, twice.code());
        BizException failAfterSuccess = assertThrows(BizException.class, succeeded::fail);
        assertEquals(ErrorCode.PAYMENT_FAILED, failAfterSuccess.code());
    }

    @Test
    @DisplayName("充值/提现/冻结金额必须为正")
    void amountMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> RechargeOrder.pending(
                2L, "recharge:2", 2001L, Money.ZERO, "MOCK", NOW));
        assertThrows(IllegalArgumentException.class, () -> WithdrawRequest.pending(
                3L, "withdraw:3", 2001L, Money.ZERO, NOW));
        assertThrows(IllegalArgumentException.class, () -> WalletHold.held(
                4L, "hold:withdraw:3", 2001L, Money.ZERO,
                LedgerEntry.RefType.WITHDRAW, 3L, NOW));
    }

    @Test
    @DisplayName("提现申请只能从 PENDING 走向终态，终态间不可互转")
    void withdrawStatusMachine() {
        WithdrawRequest pending = WithdrawRequest.pending(11L, "withdraw:11", 2001L,
                Money.ofCents(300), NOW);
        assertTrue(pending.pending());

        WithdrawRequest approved = pending.approve(9002L, "ok", NOW.plusSeconds(2));
        assertEquals(WithdrawRequest.Status.APPROVED, approved.status());
        assertEquals(9002L, approved.reviewerId());
        assertTrue(approved.terminal());
        BizException notPending = assertThrows(BizException.class,
                () -> approved.reject(9002L, "no", NOW));
        assertEquals(ErrorCode.WITHDRAW_NOT_PENDING, notPending.code());

        WithdrawRequest rejected = pending.reject(9002L, "bad", NOW.plusSeconds(3));
        assertEquals(WithdrawRequest.Status.REJECTED, rejected.status());
        WithdrawRequest cancelled = pending.cancel("expired", NOW.plusSeconds(4));
        assertEquals(WithdrawRequest.Status.CANCELLED, cancelled.status());
        assertNull(cancelled.reviewerId());
    }

    @Test
    @DisplayName("冻结记录 HELD -> RELEASED/REFUNDED 只能推进一次")
    void holdStatusMachine() {
        WalletHold held = WalletHold.held(21L, "hold:withdraw:21", 2001L,
                Money.ofCents(300), LedgerEntry.RefType.WITHDRAW, 21L, NOW);
        assertTrue(held.held());
        WalletHold released = held.release(NOW.plusSeconds(1));
        assertEquals(WalletHold.Status.RELEASED, released.status());
        assertNotNull(released.releasedAt());
        assertThrows(BizException.class, () -> released.refund(NOW));

        WalletHold refunded = held.refund(NOW.plusSeconds(1));
        assertEquals(WalletHold.Status.REFUNDED, refunded.status());
        BizException again = assertThrows(BizException.class, () -> refunded.release(NOW));
        assertEquals(ErrorCode.HOLD_NOT_FOUND, again.code());

        assertThrows(IllegalArgumentException.class, () -> new WalletHold(
                22L, "hold:22", 2001L, Money.ofCents(10), WalletHold.Status.RELEASED,
                LedgerEntry.RefType.SETTLE, 1L, NOW, NOW));
    }
}
