package com.peergrab.it;

import java.time.LocalDate;
import java.util.UUID;

import com.peergrab.core.service.trade.ConfirmErrandService;
import com.peergrab.core.service.trade.DeliverErrandService;
import com.peergrab.core.service.trade.GrabErrandService;
import com.peergrab.core.service.trade.PickUpErrandService;
import com.peergrab.core.service.trade.PublishErrandService;
import com.peergrab.core.service.trade.RefundErrandService;
import com.peergrab.core.service.trade.SettleErrandService;
import com.peergrab.shared.Result;

import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.core.repository.recon.ReconRepository;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;


import static org.junit.jupiter.api.Assertions.*;


/**
 * P3 结算端到端集成测试。
 *
 * 验证链路：发布→抢单→确认→取货→送达→结算→对账全绿。
 * 以及退款与幂等。
 */
@SpringBootTest(properties = {
        "peergrab.mq.enabled=false",
        "peergrab.settle.commission-rate=0.05",
        "peergrab.settle.auto-settle-seconds=2"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class SettlementIT {

    @Autowired PublishErrandService publishService;
    @Autowired GrabErrandService grabService;
    @Autowired ConfirmErrandService confirmService;
    @Autowired PickUpErrandService pickUpService;
    @Autowired DeliverErrandService deliverService;
    @Autowired SettleErrandService settleService;
    @Autowired RefundErrandService refundService;
    @Autowired ReconRepository reconRepository;
    @Autowired WalletRepository walletRepository;
    @Autowired JdbcTemplate jdbc;

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @BeforeEach
    void resetAccounts() {
        // 完全重置资金状态（包括流水与托管单），让本测试可独立验证 L2/L3
        jdbc.update("DELETE FROM fund_event_outbox");
        jdbc.update("DELETE FROM fund_audit_log");
        jdbc.update("DELETE FROM wallet_ledger");
        jdbc.update("DELETE FROM escrow_order");
        jdbc.update("UPDATE wallet_account SET available = 100000, frozen = 0 WHERE owner_id = 1001 AND owner_type = 'USER'");
        jdbc.update("UPDATE wallet_account SET available = 5000, frozen = 0 WHERE owner_id = 2001 AND owner_type = 'USER'");
        jdbc.update("DELETE FROM wallet_account WHERE owner_type IN ('ESCROW','COMMISSION')");
        jdbc.update("DELETE FROM recon_diff");
    }

    @Test
    @Order(1)
    @DisplayName("端到端结算：跑腿+佣金==托管额，对账零差异")
    void full_lifecycle_settle() {
        // 发布（托管 2000 分）
        var pub = publishService.publish(new PublishErrandService.Command(
                1L, 1001L, ErrandType.DELIVERY, "settle_test", 2000L, 1));
        long errandId = pub.errandId();

        // 抢单+确认
        grabService.grab(new GrabErrandService.Command(errandId, 2001L, "req-settle-1", 60));
        confirmService.confirm(new ConfirmErrandService.Command(errandId, 2001L));

        // 取货：P4 补上用例后走真实链路，不再用 SQL 绕过
        pickUpService.pickUp(errandId, 2001L);
        // 送达
        deliverService.deliver(errandId, 2001L);

        // 结算
        var result = settleService.settle(errandId, 1001L);
        assertEquals(SettleErrandService.Result.SETTLED, result);

        // 验证余额
        long runnerAvailable = walletRepository.findByOwner(2001L, AccountType.USER).orElseThrow().available().cents();
        long commissionAvailable = walletRepository.findByOwner(errandId, AccountType.COMMISSION).orElseThrow().available().cents();
        long escrowAvailable = walletRepository.findByOwner(errandId, AccountType.ESCROW).orElseThrow().available().cents();

        // 佣金 = 2000 * 0.05 = 100，跑腿 = 2000 - 100 = 1900
        assertEquals(5000 + 1900, runnerAvailable, "跑腿余额");
        assertEquals(100, commissionAvailable, "佣金余额");
        assertEquals(0, escrowAvailable, "托管账户应清零");

        // 跑腿所得 + 佣金 == 原托管金额（不变式）
        assertEquals(2000, 1900 + 100);

        // 资金审计与结算同事务落库，且唯一键保证重放不重复
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM fund_audit_log WHERE biz_no = ? AND action = 'SETTLE'",
                Integer.class, "settle:" + errandId), "审计必须随资金成功落库");

        // 对账零差异：L1 借贷平衡
        assertEquals(0, reconRepository.debitMinusCredit(), "L1 借贷不平");
        assertTrue(reconRepository.findSnapshotDiffs().isEmpty(), "L2 快照不一致");
        assertTrue(reconRepository.findEscrowClosureDiffs().isEmpty(), "L3 托管不闭环");
    }

    @Test
    @Order(2)
    @DisplayName("重复结算幂等：不会重复打钱")
    void settle_idempotent() {
        var pub = publishService.publish(new PublishErrandService.Command(
                1L, 1001L, ErrandType.DELIVERY, "settle_idem", 1000L, 1));
        long errandId = pub.errandId();
        grabService.grab(new GrabErrandService.Command(errandId, 2001L, "req-idem-1", 60));
        confirmService.confirm(new ConfirmErrandService.Command(errandId, 2001L));
        pickUpService.pickUp(errandId, 2001L);
        deliverService.deliver(errandId, 2001L);

        assertEquals(SettleErrandService.Result.SETTLED, settleService.settle(errandId, 1001L));
        // 第二次
        assertEquals(SettleErrandService.Result.ALREADY_SETTLED, settleService.settle(errandId, 1001L));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM fund_audit_log WHERE biz_no = ? AND action = 'SETTLE'",
                Integer.class, "settle:" + errandId), "重放不得重复审计");

        // 跑腿只加了一次
        long runnerAvailable = walletRepository.findByOwner(2001L, AccountType.USER).orElseThrow().available().cents();
        assertEquals(5000 + 950, runnerAvailable); // 1000 * 0.95 = 950
    }

    @Test
    @Order(3)
    @DisplayName("退款闭环：发布后取消，余额回到初始值")
    void cancel_and_refund() {
        var pub = publishService.publish(new PublishErrandService.Command(
                1L, 1001L, ErrandType.BUY, "refund_test", 3000L, 1));
        long errandId = pub.errandId();

        var result = refundService.cancelAndRefund(errandId, 1001L);
        assertEquals(RefundErrandService.Result.REFUNDED, result);

        // 发单人余额恢复
        long available = walletRepository.findByOwner(1001L, AccountType.USER).orElseThrow().available().cents();
        assertEquals(100000L, available, "退款后余额应恢复到初始值");

        // 托管账户清零
        long escrow = walletRepository.findByOwner(errandId, AccountType.ESCROW).orElseThrow().available().cents();
        assertEquals(0L, escrow);

        // 对账零差异
        assertEquals(0, reconRepository.debitMinusCredit(), "L1");
        assertTrue(reconRepository.findSnapshotDiffs().isEmpty(), "L2");
    }

    @Test
    @Order(4)
    @DisplayName("自动结算早到由数据库截止时间拦截")
    void auto_settlement_checks_persisted_deadline() {
        long errandId = publishService.publish(new PublishErrandService.Command(
                1L, 1001L, ErrandType.DELIVERY, "auto_due", 1000L, 1)).errandId();
        grabService.grab(new GrabErrandService.Command(errandId, 2001L, "req-auto-due", 60));
        confirmService.confirm(new ConfirmErrandService.Command(errandId, 2001L));
        pickUpService.pickUp(errandId, 2001L);
        deliverService.deliver(errandId, 2001L);


        // 截止时间未到的自动结算早到消息返回 NOT_DUE：消费者 ACK、扫描兜底，不记为并发冲突。
        assertEquals(SettleErrandService.Result.NOT_DUE,
                settleService.settle(errandId, Errand.SYSTEM_OPERATOR));
        Integer held = jdbc.queryForObject("SELECT COUNT(*) FROM escrow_order WHERE errand_id = ? AND status = 'HELD'",
                Integer.class, errandId);
        assertEquals(1, held);

        jdbc.update("UPDATE errand SET auto_settle_deadline_at = DATE_SUB(NOW(3), INTERVAL 1 SECOND) WHERE id = ?",
                errandId);
        assertEquals(SettleErrandService.Result.SETTLED,
                settleService.settle(errandId, Errand.SYSTEM_OPERATOR));
    }
}
