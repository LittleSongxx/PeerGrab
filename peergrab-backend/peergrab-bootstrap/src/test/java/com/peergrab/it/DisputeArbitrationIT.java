package com.peergrab.it;

import com.peergrab.shared.Result;

import com.peergrab.core.service.trade.ArbitrateErrandService;
import com.peergrab.core.service.trade.ConfirmErrandService;
import com.peergrab.core.service.trade.DeliverErrandService;
import com.peergrab.core.service.trade.DisputeErrandService;
import com.peergrab.core.service.trade.GrabErrandService;
import com.peergrab.core.service.trade.PickUpErrandService;
import com.peergrab.core.service.trade.PublishErrandService;
import com.peergrab.core.service.dispute.SubmitDisputeEvidenceService;
import com.peergrab.core.service.identity.FileService;
import com.peergrab.core.model.dispute.ArbitrationRecord;
import com.peergrab.core.model.dispute.DisputeCase;
import com.peergrab.core.repository.dispute.DisputeRepository;
import com.peergrab.core.model.errand.ArbitrationFavor;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.identity.StoredFile;
import com.peergrab.core.integration.storage.FileStorage;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4：争议 → 双方证据 → SPLIT 部分分账 → 资金/状态/裁决记录闭环。
 *
 * <p>覆盖三件最容易出错的事：
 * <ol>
 *   <li>SPLIT 的账务恒等（跑腿净额 + 佣金 + 发单人退款 = 托管总额）与业务号 arbitrate:{id}；</li>
 *   <li>裁决记录 + 争议 RESOLVED 与资金在同一个事务结果里；</li>
 *   <li>同争议重放返回 ALREADY_DONE 且不重复入账。</li>
 * </ol>
 * 以及争议证据文件对“交易双方”的下载授权。
 */
@SpringBootTest(properties = {"peergrab.mq.enabled=false"})
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class DisputeArbitrationIT {

    private static final long PUBLISHER = 1001L;
    private static final long RUNNER = 2001L;
    private static final long OTHER_RUNNER = 2002L;
    private static final long ARBITRATOR = 9001L;
    private static final long BASE = 980_000_000_000L;

    @Autowired PublishErrandService publishService;
    @Autowired GrabErrandService grabService;
    @Autowired ConfirmErrandService confirmService;
    @Autowired PickUpErrandService pickUpService;
    @Autowired DeliverErrandService deliverService;
    @Autowired DisputeErrandService disputeService;
    @Autowired SubmitDisputeEvidenceService evidenceService;
    @Autowired ArbitrateErrandService arbitrateService;
    @Autowired DisputeRepository disputeRepository;
    @Autowired ErrandRepository errandRepository;
    @Autowired FileStorage fileStorage;
    @Autowired FileService fileService;
    @Autowired JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Value("${peergrab.files.storage-dir:./target/test-files}")
    String storageDir;

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @BeforeEach
    void resetWallets() {
        jdbc.update("UPDATE wallet_account SET available = 100000, frozen = 0 WHERE owner_id = ? AND owner_type = 'USER'", PUBLISHER);
        jdbc.update("UPDATE wallet_account SET available = 5000, frozen = 0 WHERE owner_id = ? AND owner_type = 'USER'", RUNNER);
        jdbc.update("UPDATE wallet_account SET available = 5000, frozen = 0 WHERE owner_id = ? AND owner_type = 'USER'", OTHER_RUNNER);
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM arbitration_record WHERE errand_id >= ?", BASE);
        jdbc.update("DELETE FROM dispute_evidence WHERE dispute_id IN (SELECT id FROM dispute_case WHERE errand_id >= ?)", BASE);
        jdbc.update("DELETE FROM dispute_case WHERE errand_id >= ?", BASE);
        jdbc.update("DELETE FROM wallet_ledger WHERE ref_id >= ?", BASE);
        jdbc.update("DELETE FROM escrow_order WHERE errand_id >= ?", BASE);
        jdbc.update("DELETE FROM errand WHERE id >= ?", BASE);
        jdbc.update("DELETE FROM wallet_account WHERE owner_id >= ? AND owner_type IN ('ESCROW','COMMISSION')", BASE);
    }

    private long publishAndDeliver(String title) {
        var published = publishService.publish(new PublishErrandService.Command(
                1L, PUBLISHER, ErrandType.DELIVERY, title, 1000L, 1));
        long errandId = published.errandId();
        assertTrue(errandId >= BASE, "snowflake id 应远大于测试基线: " + errandId);
        var grabbed = grabService.grab(new GrabErrandService.Command(
                errandId, RUNNER, UUID.randomUUID().toString()));
        assertTrue(grabbed.grabbed(), "抢单应成功: " + grabbed.code());
        confirmService.confirm(new ConfirmErrandService.Command(errandId, RUNNER));
        pickUpService.pickUp(errandId, RUNNER);
        deliverService.deliver(errandId, RUNNER);
        return errandId;
    }

    private long openDispute(long errandId) {
        disputeService.raise(errandId, PUBLISHER, "delivery not received");
        return disputeRepository.findByErrandId(errandId)
                .orElseThrow(() -> new AssertionError("发起争议后应存在 dispute_case"))
                .id();
    }

    @Test
    @DisplayName("争议→证据→SPLIT 裁决：账务恒等、记录落库、争议 RESOLVED、重放幂等")
    void splitArbitrationIsBalancedAndIdempotent() {
        long errandId = publishAndDeliver("split_arbitration");
        long disputeId = openDispute(errandId);

        var publisherEvidence = evidenceService.submit(errandId, PUBLISHER, null, "did not receive the item");
        assertEquals("PUBLISHER", publisherEvidence.side().name());
        var runnerEvidence = evidenceService.submit(errandId, RUNNER, null, "handed over at the door");
        assertEquals("RUNNER", runnerEvidence.side().name());
        assertEquals(DisputeCase.Status.ARBITRATING,
                disputeRepository.findById(disputeId).orElseThrow().status());

        var result = arbitrateService.decideByDisputeId(
                disputeId, ArbitrationFavor.SPLIT, 600L, "half refund", ARBITRATOR);
        assertEquals(ArbitrateErrandService.Result.SPLIT_SETTLED, result);

        assertEquals(ErrandStatus.SETTLED, errandRepository.findById(errandId).orElseThrow().status());
        assertEquals("RELEASED", jdbc.queryForObject(
                "SELECT status FROM escrow_order WHERE errand_id = ?", String.class, errandId));
        assertEquals("RESOLVED", jdbc.queryForObject(
                "SELECT status FROM dispute_case WHERE id = ?", String.class, disputeId));

        ArbitrationRecord record = disputeRepository.findArbitrationByDispute(disputeId).orElseThrow();
        assertEquals(ArbitrationFavor.SPLIT, record.favor());
        assertEquals(600L, record.runnerGrossCents());
        assertEquals(570L, record.runnerNetCents());
        assertEquals(30L, record.commissionCents());
        assertEquals(400L, record.publisherRefundCents());
        assertEquals("arbitrate:" + errandId, record.bizNo());
        assertEquals(9001L, record.arbitratorId());
        assertEquals(1000L, record.runnerNetCents() + record.commissionCents() + record.publisherRefundCents());

        assertEquals(4, countLedger("arbitrate:" + errandId));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE WHEN direction = 'DEBIT' THEN amount ELSE -amount END), 0)
                  FROM wallet_ledger WHERE biz_no = ?
                """, java.math.BigDecimal.class, "arbitrate:" + errandId).compareTo(java.math.BigDecimal.ZERO));
        assertEquals(99400L, balanceOf(PUBLISHER));
        assertEquals(5570L, balanceOf(RUNNER));
        assertEquals(30L, balanceOfCommission(errandId));

        // 重放：返回 ALREADY_DONE，不再产生任何资金流水。
        var replay = arbitrateService.decideByDisputeId(
                disputeId, ArbitrationFavor.SPLIT, 600L, "half refund", ARBITRATOR);
        assertEquals(ArbitrateErrandService.Result.ALREADY_DONE, replay);
        assertEquals(4, countLedger("arbitrate:" + errandId));
        assertEquals(99400L, balanceOf(PUBLISHER));
    }

    @Test
    @DisplayName("争议证据文件：交易双方与仲裁员可读，与该争议无关的跑腿被拒绝")
    void disputeEvidenceFileIsReadableByBothPartiesOnly() throws Exception {
        long errandId = publishAndDeliver("evidence_file_auth");
        openDispute(errandId);
        StoredFile file = fileStorage.store(PUBLISHER, StoredFile.Purpose.DISPUTE_EVIDENCE,
                "proof.png", "image/png", "dispute-proof".getBytes(StandardCharsets.UTF_8));
        try {
            evidenceService.submit(errandId, PUBLISHER, file.id(), "photo proof");

            assertDoesNotThrow(() -> fileService.load(RUNNER, Set.of(Role.USER), file.id()),
                    "对方当事人应能读取争议证据");
            assertDoesNotThrow(() -> fileService.load(ARBITRATOR, Set.of(Role.ARBITRATOR), file.id()),
                    "仲裁员应能读取争议证据");

            BizException denied = assertThrows(BizException.class,
                    () -> fileService.load(OTHER_RUNNER, Set.of(Role.USER), file.id()));
            assertEquals(ErrorCode.ROLE_NOT_ALLOWED, denied.code());
        } finally {
            String storageKey = jdbc.queryForObject(
                    "SELECT storage_key FROM stored_file WHERE id = ?", String.class, file.id());
            jdbc.update("DELETE FROM stored_file WHERE id = ?", file.id());
            deleteStorageFile(storageKey);
        }
    }

    private int countLedger(String bizNo) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM wallet_ledger WHERE biz_no = ?", Integer.class, bizNo);
        return count == null ? 0 : count;
    }

    private long balanceOf(long userId) {
        Long balance = jdbc.queryForObject("""
                SELECT available FROM wallet_account WHERE owner_id = ? AND owner_type = 'USER'
                """, Long.class, userId);
        return balance == null ? 0L : balance;
    }

    private long balanceOfCommission(long errandId) {
        Long balance = jdbc.queryForObject("""
                SELECT available FROM wallet_account WHERE owner_id = ? AND owner_type = 'COMMISSION'
                """, Long.class, errandId);
        return balance == null ? 0L : balance;
    }

    private void deleteStorageFile(String storageKey) throws Exception {
        if (storageKey == null || storageKey.isBlank()) {
            return;
        }
        Path base = Paths.get(storageDir);
        if (!base.isAbsolute()) {
            base = Paths.get(System.getProperty("user.dir")).resolve(base);
        }
        Files.deleteIfExists(base.resolve(storageKey).normalize());
    }
}
