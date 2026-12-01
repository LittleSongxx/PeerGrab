package com.peergrab.core.repository.payment;

import com.peergrab.core.model.payment.RechargeOrder;
import com.peergrab.core.model.payment.WalletHold;
import com.peergrab.core.model.payment.WithdrawRequest;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.shared.Money;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 充值单/提现申请/冻结记录的 JDBC 往返与状态 CAS（H2 MySQL 模式）。 */
class JdbcPaymentRepositoryTest {

    private JdbcTemplate jdbc;
    private JdbcPaymentRepository repository;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:payment_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE recharge_order (
                    id BIGINT PRIMARY KEY, biz_no VARCHAR(64) NOT NULL,
                    user_id BIGINT NOT NULL, amount_cents BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL DEFAULT 'PENDING', channel VARCHAR(16) NOT NULL,
                    channel_trade_no VARCHAR(64), created_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP,
                    paid_at TIMESTAMP(3), request_id VARCHAR(48), next_attempt_at TIMESTAMP(3), attempt_token VARCHAR(36),
                    UNIQUE (user_id, request_id), CONSTRAINT uk_recharge_biz UNIQUE (biz_no))
                """);
        jdbc.execute("""
                CREATE TABLE withdraw_request (
                    id BIGINT PRIMARY KEY, biz_no VARCHAR(64) NOT NULL,
                    user_id BIGINT NOT NULL, amount_cents BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL DEFAULT 'PENDING', reviewer_id BIGINT,
                    review_comment VARCHAR(255), created_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP,
                    reviewed_at TIMESTAMP(3), request_id VARCHAR(48), next_attempt_at TIMESTAMP(3), attempt_token VARCHAR(36),
                    channel_trade_no VARCHAR(64), UNIQUE (user_id, request_id), CONSTRAINT uk_withdraw_biz UNIQUE (biz_no))
                """);
        jdbc.execute("""
                CREATE TABLE wallet_hold (
                    id BIGINT PRIMARY KEY, biz_no VARCHAR(64) NOT NULL,
                    user_id BIGINT NOT NULL, amount_cents BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL DEFAULT 'HELD', ref_type VARCHAR(24) NOT NULL,
                    ref_id BIGINT NOT NULL, created_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP,
                    released_at TIMESTAMP(3), CONSTRAINT uk_hold_biz UNIQUE (biz_no))
                """);
        repository = new JdbcPaymentRepository(jdbc);
    }

    @Test
    @DisplayName("充值单落库 -> 支付成功 -> 状态/渠道流水号/paid_at 可回读")
    void rechargeLifecycle() {
        RechargeOrder pending = RechargeOrder.pending(101L, "recharge-req:r1", 2001L,
                Money.ofCents(500), "MOCK", Instant.now());
        repository.insertRecharge(pending, "r1");

        RechargeOrder found = repository.findRechargeById(101L).orElseThrow();
        assertEquals(RechargeOrder.Status.PENDING, found.status());
        assertEquals(500, found.amount().cents());
        assertNull(found.paidAt());
        assertTrue(repository.findRechargeByRequest(2001L, "r1").isPresent());

        assertTrue(repository.claim(PaymentRepository.Work.RECHARGE, 101L, "attempt"));
        assertFalse(repository.claim(PaymentRepository.Work.RECHARGE, 101L, "racer"));
        assertFalse(repository.finishRecharge(101L, "racer", RechargeOrder.Status.SUCCEEDED, "wrong"));
        assertTrue(repository.finishRecharge(101L, "attempt", RechargeOrder.Status.SUCCEEDED, "MOCK-PAY-101"));
        RechargeOrder paid = repository.findRechargeById(101L).orElseThrow();
        assertEquals(RechargeOrder.Status.SUCCEEDED, paid.status());
        assertEquals("MOCK-PAY-101", paid.channelTradeNo());
        assertNotNull(paid.paidAt());

        assertFalse(repository.finishRecharge(101L, "attempt", RechargeOrder.Status.SUCCEEDED, "again"), "非 PENDING 不能再次成功");
        assertFalse(repository.finishRecharge(101L, "attempt", RechargeOrder.Status.FAILED, null), "非 PENDING 不能标记失败");

        assertEquals(1, repository.countRecharges(2001L));
        assertEquals(1, repository.listRecharges(2001L, 10, 0).size());
        assertThrows(DuplicateKeyException.class, () -> repository.insertRecharge(
                RechargeOrder.pending(102L, "recharge:102", 2001L, Money.ofCents(1), "MOCK", Instant.now()), "r1"));
    }

    @Test
    @DisplayName("提现单状态 CAS：只有 PENDING 能推进一次，重复审核返回 false")
    void withdrawStatusCas() {
        repository.insertWithdraw(WithdrawRequest.pending(201L, "withdraw-req:w1", 2001L,
                Money.ofCents(300), Instant.now()), "w1");
        assertTrue(repository.casWithdrawStatus(201L, WithdrawRequest.Status.PENDING,
                WithdrawRequest.Status.APPROVED, 9002L, "ok"));
        assertFalse(repository.casWithdrawStatus(201L, WithdrawRequest.Status.PENDING,
                WithdrawRequest.Status.APPROVED, 9002L, "again"));

        WithdrawRequest approved = repository.findWithdrawById(201L).orElseThrow();
        assertEquals(WithdrawRequest.Status.APPROVED, approved.status());
        assertEquals(9002L, approved.reviewerId());
        assertEquals("ok", approved.reviewComment());
        assertNotNull(approved.reviewedAt());
        assertEquals(1, repository.countWithdrawsByUser(2001L));
        assertEquals(1, repository.listWithdrawsByStatus(WithdrawRequest.Status.APPROVED, 10).size());

        repository.insertWithdraw(WithdrawRequest.pending(202L, "withdraw-req:w2", 2001L,
                Money.ofCents(100), Instant.now()), "w2");
        assertEquals(1, repository.listPendingCreatedBefore(
                Instant.now().plusSeconds(60), 10).size());
        assertEquals(2, repository.listWithdrawsByUser(2001L, 10, 0).size());
    }

    @Test
    @DisplayName("冻结记录：按业务引用查找，HELD -> RELEASED 只能推进一次")
    void holdLifecycle() {
        repository.insertWithdraw(WithdrawRequest.pending(301L, "withdraw:301", 2001L,
                Money.ofCents(300), Instant.now()), "w3");
        repository.insertHold(WalletHold.held(401L, "hold:withdraw:301", 2001L,
                Money.ofCents(300), LedgerEntry.RefType.WITHDRAW, 301L, Instant.now()));

        WalletHold held = repository.findHoldByRef(LedgerEntry.RefType.WITHDRAW, 301L).orElseThrow();
        assertEquals(WalletHold.Status.HELD, held.status());
        assertEquals(300, held.amount().cents());

        assertTrue(repository.casHoldStatus(401L, WalletHold.Status.HELD, WalletHold.Status.RELEASED));
        WalletHold released = repository.findHoldByRef(LedgerEntry.RefType.WITHDRAW, 301L).orElseThrow();
        assertEquals(WalletHold.Status.RELEASED, released.status());
        assertNotNull(released.releasedAt());
        assertFalse(repository.casHoldStatus(401L, WalletHold.Status.HELD, WalletHold.Status.REFUNDED));
    }
}
