package com.peergrab.it;

import org.junit.jupiter.api.Assumptions;

import com.peergrab.shared.Result;

import com.peergrab.core.service.trade.PublishErrandService;
import com.peergrab.core.service.trade.SettleErrandService;
import com.peergrab.core.model.errand.ErrandType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeout;

/** Money must commit with its outbox record even when the configured broker cannot be reached. */
@SpringBootTest(properties = {
        "peergrab.mq.enabled=true",
        "peergrab.mq.endpoints=127.0.0.1:39999"
})
@EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class FundOutboxWithoutBrokerIT {

    @Autowired PublishErrandService publish;
    @Autowired SettleErrandService settle;
    @Autowired JdbcTemplate jdbc;

    @Test
    void settlementCommitsAndEventRemainsPendingWhenBrokerIsDown() {
        MiddlewareAvailable.require();
        long publisher = 8_000_000_000L + Math.abs(UUID.randomUUID().getMostSignificantBits() % 500_000_000L);
        long runner = publisher + 500_000_000L;
        jdbc.update("""
                INSERT INTO wallet_account (id, owner_id, owner_type, available, frozen, version)
                VALUES (?, ?, 'USER', 10000, 0, 0), (?, ?, 'USER', 0, 0, 0)
                """, publisher, publisher, runner, runner);

        long errandId = publish.publish(new PublishErrandService.Command(
                1, publisher, ErrandType.DELIVERY, "outbox broker outage " + UUID.randomUUID(),
                1000, 1)).errandId();
        // This test isolates the funds boundary; fulfillment transitions have their own tests.
        jdbc.update("""
                UPDATE errand SET status = 'DELIVERED', grabber_id = ?, slot_taken = 1,
                                  delivered_at = NOW(3), version = version + 1
                 WHERE id = ?
                """, runner, errandId);

        // The durable fund event is committed in MySQL; an unavailable Broker must not
        // delay the already-committed use-case result through best-effort cache double deletion.
        assertTimeout(Duration.ofSeconds(5), () ->
                assertEquals(SettleErrandService.Result.SETTLED, settle.settle(errandId, publisher)));
        assertEquals("PENDING", jdbc.queryForObject(
                "SELECT status FROM fund_event_outbox WHERE biz_no = ?", String.class,
                "settle:" + errandId));
        assertEquals(3, jdbc.queryForObject(
                "SELECT COUNT(*) FROM wallet_ledger WHERE biz_no = ?", Integer.class,
                "settle:" + errandId));
    }
}
