package com.peergrab.it;

import com.peergrab.core.repository.recon.ReconRepository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Real MySQL checks shared by production reconciliation and the standalone fund audit. */
@SpringBootTest(properties = "peergrab.mq.enabled=false")
@EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
@Transactional
class SettlementReconciliationIT {
    private static final long TASK = 987_123_456_700L;
    private static final long ESCROW = TASK + 2;
    private static final long COMMISSION = TASK + 3;
    @Autowired JdbcTemplate jdbc;
    @Autowired ReconRepository reconciliation;

    @BeforeAll
    static void middleware() {
        MiddlewareAvailable.require();
    }

    @BeforeEach
    void taskAndAccounts() {
        jdbc.update("""
                INSERT INTO errand (id, campus_id, publisher_id, grabber_id, type, title,
                                    reward_amount, slot_total, slot_taken, status)
                VALUES (?, 1, 1001, 2001, 'DELIVERY', 'reconciliation fixture', 1000, 1, 1, 'SETTLED')
                """, TASK);
        jdbc.update("INSERT INTO escrow_order (id, campus_id, errand_id, publisher_id, amount, status) "
                + "VALUES (?, 1, ?, 1001, 1000, 'RELEASED')", TASK + 1, TASK);
        jdbc.update("INSERT INTO wallet_account (id, owner_id, owner_type) VALUES (?, ?, 'ESCROW')",
                ESCROW, TASK);
        jdbc.update("INSERT INTO wallet_account (id, owner_id, owner_type) VALUES (?, ?, 'COMMISSION')",
                COMMISSION, TASK);
    }

    @ParameterizedTest
    @CsvSource({"false,0", "false,50", "true,0", "true,30"})
    void acceptsOrdinaryAndSplitSettlementsWithOrWithoutCommission(boolean split, long commission)
            throws Exception {
        settlement(split, commission);
        assertFlagged(false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "amount", "account", "record", "missing-record", "biz-no", "extra", "ref"})
    void stillRejectsCorruptSplitSettlements(String corruption) throws Exception {
        settlement(true, 30);
        switch (corruption) {
            case "missing" -> jdbc.update("DELETE FROM wallet_ledger WHERE id = ?", TASK + 12);
            case "amount" -> jdbc.update("UPDATE wallet_ledger SET amount = amount + 1 WHERE id = ?", TASK + 12);
            case "account" -> jdbc.update("UPDATE wallet_ledger SET account_id = ? WHERE id = ?",
                    userAccount(2002), TASK + 12);
            case "record" -> jdbc.update("UPDATE arbitration_record SET runner_gross_cents = 601 WHERE errand_id = ?", TASK);
            case "missing-record" -> jdbc.update("DELETE FROM arbitration_record WHERE errand_id = ?", TASK);
            case "biz-no" -> jdbc.update("UPDATE wallet_ledger SET biz_no = ? WHERE ref_id = ?", "wrong:" + TASK, TASK);
            case "extra" -> ledger(15, "arbitrate:" + TASK, userAccount(2002), "CREDIT", 1);
            case "ref" -> jdbc.update("UPDATE wallet_ledger SET ref_id = ref_id + 1 WHERE id = ?", TASK + 12);
            default -> throw new IllegalArgumentException(corruption);
        }
        assertFlagged(true);
    }

    @Test
    void archivedTaskAccountsRemainReconcilable() throws Exception {
        settlement(true, 30);
        jdbc.update("""
                INSERT INTO wallet_account_archive
                    (id, owner_id, owner_type, available, frozen, version, created_at, archive_reason)
                SELECT id, owner_id, owner_type, available, frozen, version, created_at, 'reconciliation-test'
                  FROM wallet_account WHERE id IN (?, ?)
                """, ESCROW, COMMISSION);
        jdbc.update("DELETE FROM wallet_account WHERE id IN (?, ?)", ESCROW, COMMISSION);
        assertFlagged(false);
    }

    @Test
    void ordinarySettlementCannotPayAnUnrelatedUser() throws Exception {
        settlement(false, 50);
        jdbc.update("UPDATE wallet_ledger SET account_id = ? WHERE id = ?", userAccount(2002), TASK + 12);
        assertFlagged(true);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 50})
    void historicalSharedWalletSettlementsRemainValid(long commission) throws Exception {
        settlement(false, commission);
        sharedWallets();
        jdbc.update("UPDATE wallet_ledger SET account_id = -1 WHERE id = ?", TASK + 11);
        jdbc.update("UPDATE wallet_ledger SET account_id = -2 WHERE id = ?", TASK + 13);
        jdbc.update("DELETE FROM wallet_account WHERE id IN (?, ?)", ESCROW, COMMISSION);
        assertFlagged(false);
    }

    @Test
    void newTaskCannotUseHistoricalSharedWallets() throws Exception {
        settlement(false, 50);
        sharedWallets();
        jdbc.update("UPDATE wallet_ledger SET account_id = -1 WHERE id = ?", TASK + 11);
        jdbc.update("UPDATE wallet_ledger SET account_id = -2 WHERE id = ?", TASK + 13);
        // The task wallet still exists: this is a wrong destination, not historical topology.
        assertFlagged(true);
    }

    private void sharedWallets() {
        jdbc.update("""
                INSERT INTO wallet_account (id, owner_id, owner_type)
                VALUES (-1, -1, 'ESCROW'), (-2, -2, 'COMMISSION')
                ON DUPLICATE KEY UPDATE owner_id = VALUES(owner_id)
                """);
    }

    private void settlement(boolean split, long commission) {
        String bizNo = (split ? "arbitrate:" : "settle:") + TASK;
        long gross = split ? 600 : 1000;
        if (split) {
            jdbc.update("""
                    INSERT INTO arbitration_record
                        (id, dispute_id, errand_id, arbitrator_id, favor, runner_gross_cents,
                         runner_net_cents, commission_cents, publisher_refund_cents, biz_no)
                    VALUES (?, ?, ?, 9001, 'SPLIT', ?, ?, ?, 400, ?)
                    """, TASK + 20, TASK + 21, TASK, gross, gross - commission, commission, bizNo);
        }
        ledger(11, bizNo, ESCROW, "DEBIT", 1000);
        ledger(12, bizNo, userAccount(2001), "CREDIT", gross - commission);
        if (commission > 0) ledger(13, bizNo, COMMISSION, "CREDIT", commission);
        if (split) ledger(14, bizNo, userAccount(1001), "CREDIT", 400);
    }

    private long userAccount(long ownerId) {
        return jdbc.queryForObject("SELECT id FROM wallet_account WHERE owner_id = ? AND owner_type = 'USER'",
                Long.class, ownerId);
    }

    private void ledger(long suffix, String bizNo, long accountId, String direction, long amount) {
        jdbc.update("""
                INSERT INTO wallet_ledger (id, biz_no, account_id, user_id, direction, amount,
                                           balance_after, ref_type, ref_id)
                VALUES (?, ?, ?, 1001, ?, ?, 0, 'SETTLE', ?)
                """, TASK + suffix, bizNo, accountId, direction, amount, TASK);
    }

    private void assertFlagged(boolean expected) throws Exception {
        assertEquals(expected, reconciliation.findEscrowClosureDiffs().stream()
                .anyMatch(diff -> diff.errandId() == TASK), "production reconciliation");
        String script = Files.readString(Path.of("../bench/scripts/verify_fund.sql"));
        String start = "-- BEGIN ESCROW_CLOSURE_QUERY";
        String sql = script.substring(script.indexOf(start) + start.length(),
                script.indexOf("-- END ESCROW_CLOSURE_QUERY")).strip();
        assertEquals(expected, jdbc.query(sql, (rs, n) -> rs.getLong(1)).contains(TASK),
                "standalone audit query");
    }
}
