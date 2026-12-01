package com.peergrab.it;

import com.peergrab.core.repository.wallet.JdbcFundEventOutboxRepository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {"peergrab.mq.enabled=false"})
@EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class FundOutboxDeadLetterIT {

    private static final String BIZ = "it-dead:outbox:1";

    @Autowired JdbcFundEventOutboxRepository outbox;
    @Autowired JdbcTemplate jdbc;

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM fund_event_outbox WHERE biz_no = ?", BIZ);
    }

    @Test
    void retryExhaustionMovesEventToDeadAndReplayRequeuesIt() {
        jdbc.update("""
                INSERT INTO fund_event_outbox
                    (biz_no, event_type, errand_id, publisher_id, runner_id,
                     amount_cents, commission_cents, status, retry_count, next_retry_at,
                     claim_token, claim_until)
                VALUES (?, 'SETTLED', 900001, 1001, 2001, 950, 50, 'PENDING', 0, NOW(3),
                        'claim-it', DATE_ADD(NOW(3), INTERVAL 120 SECOND))
                """, BIZ);

        assertTrue(outbox.markClaimedRetry(BIZ, "claim-it", 1, "broker down"));

        assertEquals("DEAD", jdbc.queryForObject(
                "SELECT status FROM fund_event_outbox WHERE biz_no = ?", String.class, BIZ));
        List<JdbcFundEventOutboxRepository.DeadEvent> dead = outbox.findDead(100);
        assertTrue(dead.stream().anyMatch(item -> BIZ.equals(item.event().bizNo())));
        assertTrue(outbox.countDead() >= 1);

        assertTrue(outbox.replayDead(BIZ));
        assertEquals("PENDING", jdbc.queryForObject(
                "SELECT status FROM fund_event_outbox WHERE biz_no = ?", String.class, BIZ));
        assertEquals(0, jdbc.queryForObject(
                "SELECT retry_count FROM fund_event_outbox WHERE biz_no = ?", Integer.class, BIZ));
        assertFalse(outbox.findDead(100).stream().anyMatch(item -> BIZ.equals(item.event().bizNo())));
    }
}
