package com.peergrab.it;

import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.repository.wallet.FundAuditRepository;
import com.peergrab.core.service.trade.PublishErrandService;
import com.peergrab.core.service.trade.SettleErrandService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;

/** 审计写失败必须让资金事务回滚，不能出现“钱结算了、审计没了”。 */
@SpringBootTest(properties = {"peergrab.mq.enabled=false"})
@EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class FundAuditDurabilityIT {

    @Autowired PublishErrandService publish;
    @Autowired SettleErrandService settle;
    @Autowired JdbcTemplate jdbc;
    @MockBean FundAuditRepository audit;

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @Test
    void auditFailureRollsBackSettlementAndLeavesNoLedger() {
        doThrow(new IllegalStateException("audit db unavailable"))
                .when(audit).record(anyString(), anyString(), anyLong(), anyLong(),
                        anyString(), anyBoolean(), any());

        long publisher = 8_100_000_000L + Math.abs(UUID.randomUUID().getMostSignificantBits() % 100_000_000L);
        long runner = publisher + 500_000_000L;
        jdbc.update("""
                INSERT INTO wallet_account (id, owner_id, owner_type, available, frozen, version)
                VALUES (?, ?, 'USER', 10000, 0, 0), (?, ?, 'USER', 0, 0, 0)
                """, publisher, publisher, runner, runner);

        long errandId = publish.publish(new PublishErrandService.Command(
                1, publisher, ErrandType.DELIVERY, "audit rollback " + UUID.randomUUID(),
                1000, 1)).errandId();
        jdbc.update("""
                UPDATE errand SET status = 'DELIVERED', grabber_id = ?, slot_taken = 1,
                                  delivered_at = NOW(3), version = version + 1
                 WHERE id = ?
                """, runner, errandId);

        assertThrows(RuntimeException.class, () -> settle.settle(errandId, publisher));
        assertEquals("DELIVERED", jdbc.queryForObject(
                "SELECT status FROM errand WHERE id = ?", String.class, errandId));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM wallet_ledger WHERE biz_no = ?", Integer.class, "settle:" + errandId));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM fund_event_outbox WHERE biz_no = ?", Integer.class, "settle:" + errandId));
    }
}
