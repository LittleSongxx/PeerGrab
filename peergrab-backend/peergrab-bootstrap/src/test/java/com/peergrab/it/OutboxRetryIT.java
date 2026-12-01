package com.peergrab.it;

import com.peergrab.core.repository.errand.LocalMessageRepository;
import com.peergrab.core.repository.wallet.JdbcFundEventOutboxRepository;
import com.peergrab.core.service.query.PaymentQueryService;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class OutboxRetryIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired LocalMessageRepository delayed;
    @Autowired JdbcFundEventOutboxRepository funds;
    @Autowired PaymentQueryService payments;
    @Autowired SnowflakeIdGenerator ids;

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void localMessageRetriesStopAtItsConfiguredLimit(boolean claimed) {
        String key = "retry-test:" + ids.nextId();
        delayed.enqueue(ids.nextId(), key, "test-delayed", "{}", Instant.now());
        try {
            for (int attempt = 1; attempt <= 3; attempt++) {
                if (claimed) {
                    String token = UUID.randomUUID().toString();
                    jdbc.update("UPDATE local_message SET claim_token = ? WHERE msg_key = ?", token, key);
                    assertTrue(delayed.markClaimedRetry(key, token, 3));
                } else {
                    delayed.markRetry(key, 3);
                }
                verifyAttempt("local_message", "msg_key", key, attempt);
            }
        } finally {
            jdbc.update("DELETE FROM local_message WHERE msg_key = ?", key);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fundOutboxRetriesStopAtItsConfiguredLimit(boolean claimed) {
        String key = "retry-test:" + ids.nextId();
        jdbc.update("""
                INSERT INTO fund_event_outbox
                  (biz_no, event_type, errand_id, publisher_id, runner_id, amount_cents, commission_cents)
                  VALUES (?, 'REFUNDED', ?, 1001, 2001, 500, 0)
                """, key, ids.nextId());
        try {
            for (int attempt = 1; attempt <= 3; attempt++) {
                if (claimed) {
                    String token = UUID.randomUUID().toString();
                    jdbc.update("UPDATE fund_event_outbox SET claim_token = ? WHERE biz_no = ?", token, key);
                    assertTrue(funds.markClaimedRetry(key, token, 3, "mock unavailable"));
                } else {
                    funds.markRetry(key, 3, "mock unavailable");
                }
                verifyAttempt("fund_event_outbox", "biz_no", key, attempt);
                assertEquals(attempt == 3, Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT dead_at IS NOT NULL FROM fund_event_outbox WHERE biz_no = ?", Boolean.class, key)));
            }
        } finally {
            jdbc.update("DELETE FROM fund_event_outbox WHERE biz_no = ?", key);
        }
    }

    @Test
    void extremePaymentPaginationParametersStayWithinSqlBounds() {
        assertEquals(payments.recharges(1001, 0, 1), payments.recharges(1001, Integer.MIN_VALUE, Integer.MIN_VALUE));
        assertEquals(payments.withdrawals(1001, 0, 1), payments.withdrawals(1001, Integer.MIN_VALUE, Integer.MIN_VALUE));
        assertDoesNotThrow(() -> payments.recharges(1001, Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertDoesNotThrow(() -> payments.withdrawals(1001, Integer.MAX_VALUE, Integer.MAX_VALUE));
    }

    private void verifyAttempt(String table, String keyColumn, String key, int attempt) {
        var row = jdbc.queryForMap("""
                SELECT status, retry_count, claim_token, next_retry_at > NOW(3) AS ready_later
                  FROM %s WHERE %s = ?
                """.formatted(table, keyColumn), key);
        assertEquals(attempt, row.get("retry_count"));
        assertNull(row.get("claim_token"));
        assertEquals(attempt < 3 ? "PENDING" : "DEAD", row.get("status"));
        assertEquals(attempt < 3, ((Number) row.get("ready_later")).intValue() == 1);
    }
}
