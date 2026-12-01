package com.peergrab.core.service.trade;

import com.peergrab.core.model.errand.ErrandStatusChange;

import com.peergrab.shared.Result;

import com.peergrab.core.model.credit.CreditEvent;
import com.peergrab.core.model.credit.CreditScore;
import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.repository.errand.ErrandQueryRepository;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.model.grab.SlotOutcome;
import com.peergrab.core.model.grab.GrabRecord;
import com.peergrab.core.integration.grab.CandidateQueue;
import com.peergrab.core.integration.ratelimit.GrabRateLimiter;
import com.peergrab.core.repository.grab.GrabRecordRepository;
import com.peergrab.core.integration.grab.GrabSlotStore;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import com.peergrab.shared.Money;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GrabErrandServiceTest {

    @Test
    @DisplayName("热点限流拒绝后直接返回限流码，不再访问信用分和名额裁决")
    void grab_returns_rate_limited_before_downstream_calls() {
        RejectingRateLimiter rateLimiter = new RejectingRateLimiter();
        CountingCreditRepository creditRepository = new CountingCreditRepository();
        CountingGrabSlotPort grabSlotStore = new CountingGrabSlotPort();
        GrabErrandService service = new GrabErrandService(
                grabSlotStore,
                new EmptyGrabRecordRepository(),
                new NoopCandidateQueue(),
                new EmptyErrandRepository(),
                null,
                new SnowflakeIdGenerator(1),
                null,
                null,
                creditRepository,
                new NoopErrandQueryPort(),
                40,
                5,
                new NoopRealtimeNotifier(),
                rateLimiter, metrics());

        GrabErrandService.Result result = service.grab(
                new GrabErrandService.Command(10001L, 2001L, "req-limited"));

        assertFalse(result.grabbed());
        assertEquals(ErrorCode.GRAB_RATE_LIMITED, result.code());
        assertEquals(1, rateLimiter.calls);
        assertEquals(0, creditRepository.scoreCalls, "限流后不应查询信用分");
        assertEquals(0, grabSlotStore.tryAcquireCalls, "限流后不应打 Redis Lua");
    }

    @Test
    @DisplayName("发单人自抢在 Redis 扣名额前被拒绝")
    void publisher_cannot_grab_own_errand() {
        CountingCreditRepository creditRepository = new CountingCreditRepository();
        CountingGrabSlotPort grabSlotStore = new CountingGrabSlotPort();
        Errand ownErrand = Errand.draft(10001L, 1L, 1001L, ErrandType.DELIVERY,
                "自抢测试", Money.ofCents(100), 1);
        GrabErrandService service = new GrabErrandService(
                grabSlotStore, new EmptyGrabRecordRepository(), new NoopCandidateQueue(),
                new EmptyErrandRepository(ownErrand),
                null, new SnowflakeIdGenerator(1), null, null, creditRepository,
                new NoopErrandQueryPort(), 40, 5, new NoopRealtimeNotifier(), (id, runner) -> true,
                metrics());

        var result = service.grab(new GrabErrandService.Command(10001L, 1001L, "self-grab"));
        assertEquals(ErrorCode.SELF_GRAB_FORBIDDEN, result.code());
        assertEquals(0, creditRepository.scoreCalls);
        assertEquals(0, grabSlotStore.tryAcquireCalls);
    }

    @Test
    @DisplayName("Redis 重复预占位不能冒充数据库抢中结果")
    void duplicate_reservation_is_not_reported_as_success() {
        var slot = mock(GrabSlotStore.class);
        var records = mock(GrabRecordRepository.class);
        var errands = mock(ErrandRepository.class);
        var step = mock(GrabTransactionalStep.class);
        var errand = publishedErrand();
        when(errands.findById(errand.id())).thenReturn(Optional.of(errand));
        when(records.findGrabbedByRequestId(1L, errand.id(), "same-request", 0))
                .thenReturn(Optional.empty());
        when(slot.tryAcquire(errand.id(), 2001L, "same-request")).thenReturn(SlotOutcome.DUPLICATE_REQUEST);

        var result = service(slot, records, errands, step).grab(
                new GrabErrandService.Command(errand.id(), 2001L, "same-request"));

        assertFalse(result.grabbed());
        assertEquals(ErrorCode.GRAB_CONFLICT, result.code());
        verifyNoInteractions(step);
    }

    @Test
    @DisplayName("持久化 requestId 绑定跑腿，跨用户重放不返回成功")
    void persisted_request_id_is_bound_to_runner() {
        var slot = mock(GrabSlotStore.class);
        var records = mock(GrabRecordRepository.class);
        var errands = mock(ErrandRepository.class);
        var errand = Errand.rehydrate(10001L, 1L, 1001L, ErrandType.DELIVERY,
                "测试任务", Money.ofCents(100), 1, 2001L, ErrandStatus.LOCKED,
                1, 0, 2L, java.time.Instant.now());
        when(errands.findById(errand.id())).thenReturn(Optional.of(errand));
        when(records.findGrabbedByRequestId(1L, errand.id(), "used-request", 0))
                .thenReturn(Optional.of(com.peergrab.core.model.grab.GrabRecord.grabbed(
                        9L, 1L, errand.id(), 2001L, 1, 0, "used-request")));

        var result = service(slot, records, errands, mock(GrabTransactionalStep.class)).grab(
                new GrabErrandService.Command(errand.id(), 2002L, "used-request"));

        assertEquals(ErrorCode.DUPLICATE_REQUEST, result.code());
        verifyNoInteractions(slot);
    }

    @Test
    @DisplayName("回退后的新轮次不能命中旧轮次 requestId 记录而被误报抢中")
    void stale_request_id_from_previous_round_is_not_reported_as_success() {
        var slot = mock(GrabSlotStore.class);
        var records = mock(GrabRecordRepository.class);
        var errands = mock(ErrandRepository.class);
        var step = mock(GrabTransactionalStep.class);
        // 任务已回退：round=1、PUBLISHED、无 grabber；旧轮次 round=0 留有同一 requestId 记录。
        var reopened = Errand.rehydrate(10001L, 1L, 1001L, ErrandType.DELIVERY,
                "回退任务", Money.ofCents(100), 1, null, ErrandStatus.PUBLISHED,
                0, 1, 3L, null);
        when(errands.findById(reopened.id())).thenReturn(Optional.of(reopened));
        when(records.findGrabbedByRequestId(1L, reopened.id(), "replay-request", 1))
                .thenReturn(Optional.empty());
        when(slot.tryAcquire(reopened.id(), 2002L, "replay-request"))
                .thenReturn(SlotOutcome.REQUEST_ID_CONFLICT);

        var result = service(slot, records, errands, step).grab(
                new GrabErrandService.Command(reopened.id(), 2002L, "replay-request"));

        assertFalse(result.grabbed());
        assertEquals(ErrorCode.DUPLICATE_REQUEST, result.code());
        verify(records).findGrabbedByRequestId(1L, reopened.id(), "replay-request", 1);
        verify(records, never()).findGrabbedByRequestId(1L, reopened.id(), "replay-request", 0);
    }

    @Test
    @DisplayName("Redis 名额键丢失时由数据库 CAS 抢中，后置消息失败不误报失败")
    void missing_slot_uses_database_cas_and_keeps_committed_success() {
        var slot = mock(GrabSlotStore.class);
        var records = mock(GrabRecordRepository.class);
        var errands = mock(ErrandRepository.class);
        var step = mock(GrabTransactionalStep.class);
        var timeout = mock(TimeoutTransferService.class);
        var errand = publishedErrand();
        when(errands.findById(errand.id())).thenReturn(Optional.of(errand));
        when(records.findGrabbedByRequestId(1L, errand.id(), "fallback-request", 0))
                .thenReturn(Optional.empty());
        when(slot.tryAcquire(errand.id(), 2001L, "fallback-request")).thenReturn(SlotOutcome.SLOT_MISSING);
        when(step.lockAndRecord(eq(1L), eq(errand.id()), eq(2001L), anyLong(),
                anyInt(), anyInt(), anyLong(), any(), eq("fallback-request")))
                .thenReturn(GrabTransactionalStep.LockResult.GRABBED);
        doThrow(new IllegalStateException("message store unavailable"))
                .when(timeout).scheduleFirstTimeout(eq(errand.id()), anyInt(), anyLong());

        var result = service(slot, records, errands, step, timeout).grab(
                new GrabErrandService.Command(errand.id(), 2001L, "fallback-request"));

        assertTrue(result.grabbed());
        verify(slot, never()).rollback(anyLong(), anyLong(), anyString());
    }

    @Test
    @DisplayName("Redis 陈旧满额且没有在途预占位时允许 DB CAS 恢复")
    void stale_full_slot_uses_database_cas() {
        var slot = mock(GrabSlotStore.class);
        var records = mock(GrabRecordRepository.class);
        var errands = mock(ErrandRepository.class);
        var step = mock(GrabTransactionalStep.class);
        var errand = publishedErrand();
        when(errands.findById(errand.id())).thenReturn(Optional.of(errand));
        when(slot.tryAcquire(errand.id(), 2001L, "stale-slot")).thenReturn(SlotOutcome.SLOT_FULL);
        when(slot.reservationPending(errand.id())).thenReturn(false);
        when(step.lockAndRecord(eq(1L), eq(errand.id()), eq(2001L), anyLong(),
                anyInt(), anyInt(), anyLong(), any(), eq("stale-slot")))
                .thenReturn(GrabTransactionalStep.LockResult.GRABBED);

        var result = service(slot, records, errands, step).grab(
                new GrabErrandService.Command(errand.id(), 2001L, "stale-slot"));

        assertTrue(result.grabbed());
        verify(slot).invalidate(errand.id());
    }

    @Test
    @DisplayName("事务内额度已满时撤销 Redis 预占位并返回明确错误")
    void quota_full_rolls_back_redis_reservation() {
        var slot = mock(GrabSlotStore.class);
        var records = mock(GrabRecordRepository.class);
        var errands = mock(ErrandRepository.class);
        var step = mock(GrabTransactionalStep.class);
        var errand = publishedErrand();
        when(errands.findById(errand.id())).thenReturn(Optional.of(errand));
        when(slot.tryAcquire(errand.id(), 2001L, "quota-request")).thenReturn(SlotOutcome.ACQUIRED);
        when(step.lockAndRecord(eq(1L), eq(errand.id()), eq(2001L), anyLong(),
                anyInt(), anyInt(), anyLong(), any(), eq("quota-request")))
                .thenReturn(GrabTransactionalStep.LockResult.QUOTA_FULL);

        var result = service(slot, records, errands, step).grab(
                new GrabErrandService.Command(errand.id(), 2001L, "quota-request"));

        assertEquals(ErrorCode.TOO_MANY_ONGOING, result.code());
        verify(slot).rollback(errand.id(), 2001L, "quota-request");
    }

    @Test
    @DisplayName("已锁定任务跳过名额 Lua，候选入队复用已校验信用分")
    void locked_task_skips_slot_reservation_before_candidate_offer() {
        var slot = mock(GrabSlotStore.class);
        var records = mock(GrabRecordRepository.class);
        var errands = mock(ErrandRepository.class);
        var queue = mock(CandidateQueue.class);
        var credit = mock(CreditRepository.class);
        var errand = Errand.rehydrate(10001L, 1L, 1001L, ErrandType.DELIVERY,
                "测试任务", Money.ofCents(100), 1, 2001L, ErrandStatus.LOCKED,
                1, 0, 2L, java.time.Instant.now());
        when(errands.findById(errand.id())).thenReturn(Optional.of(errand));
        when(records.findGrabbedByRequestId(1L, errand.id(), "candidate-request", 0))
                .thenReturn(Optional.empty());
        when(credit.scoreOf(2002L)).thenReturn(60);
        when(queue.offer(eq(errand.id()), eq(2002L), anyDouble())).thenReturn(7L);
        var service = new GrabErrandService(slot, records, queue, errands,
                mock(GrabTransactionalStep.class), new SnowflakeIdGenerator(1),
                mock(TimeoutTransferService.class), mock(CacheEvictSupport.class),
                credit, new NoopErrandQueryPort(), 40, 5,
                new NoopRealtimeNotifier(), (id, runner) -> true, metrics());

        var result = service.grab(new GrabErrandService.Command(errand.id(), 2002L, "candidate-request"));

        assertEquals(ErrorCode.SLOT_FULL, result.code());
        assertEquals(7L, result.candidateRank());
        verify(credit).scoreOf(2002L);
        verify(queue).offer(eq(errand.id()), eq(2002L), anyDouble());
        verify(queue, never()).size(anyLong());
        verify(slot, never()).tryAcquire(anyLong(), anyLong(), anyString());
        verify(errands, times(2)).findById(errand.id());
    }

    @Test
    @DisplayName("读取到已锁定任务后若超时回退重新开放，仍参与名额裁决")
    void reopened_task_still_attempts_grab() {
        var slot = mock(GrabSlotStore.class);
        var records = mock(GrabRecordRepository.class);
        var errands = mock(ErrandRepository.class);
        var step = mock(GrabTransactionalStep.class);
        var locked = Errand.rehydrate(10001L, 1L, 1001L, ErrandType.DELIVERY,
                "回退任务", Money.ofCents(100), 1, 2001L, ErrandStatus.LOCKED,
                1, 0, 2L, java.time.Instant.now());
        var reopened = Errand.rehydrate(10001L, 1L, 1001L, ErrandType.DELIVERY,
                "回退任务", Money.ofCents(100), 1, null, ErrandStatus.PUBLISHED,
                0, 1, 3L, null);
        when(errands.findById(locked.id())).thenReturn(Optional.of(locked), Optional.of(reopened));
        when(records.findGrabbedByRequestId(1L, locked.id(), "reopened-request", 0))
                .thenReturn(Optional.empty());
        when(slot.tryAcquire(locked.id(), 2002L, "reopened-request"))
                .thenReturn(SlotOutcome.SLOT_MISSING);
        when(step.lockAndRecord(eq(1L), eq(locked.id()), eq(2002L), eq(3L),
                eq(1), eq(1), anyLong(), eq(ErrandStatus.PUBLISHED), eq("reopened-request")))
                .thenReturn(GrabTransactionalStep.LockResult.GRABBED);

        var result = service(slot, records, errands, step).grab(
                new GrabErrandService.Command(locked.id(), 2002L, "reopened-request"));

        assertTrue(result.grabbed());
        verify(slot).tryAcquire(locked.id(), 2002L, "reopened-request");
    }

    @Test
    @DisplayName("满额时复用刚读取的任务状态，不重复查询")
    void slot_full_reuses_current_task_snapshot() {
        var slot = mock(GrabSlotStore.class);
        var records = mock(GrabRecordRepository.class);
        var errands = mock(ErrandRepository.class);
        var published = publishedErrand();
        var locked = Errand.rehydrate(published.id(), 1L, 1001L, ErrandType.DELIVERY,
                "测试任务", Money.ofCents(100), 1, 2001L, ErrandStatus.LOCKED,
                1, 0, 2L, java.time.Instant.now());
        when(errands.findById(published.id())).thenReturn(Optional.of(published), Optional.of(locked));
        when(slot.tryAcquire(published.id(), 2002L, "full-request"))
                .thenReturn(SlotOutcome.SLOT_FULL);

        var result = service(slot, records, errands, mock(GrabTransactionalStep.class)).grab(
                new GrabErrandService.Command(published.id(), 2002L, "full-request"));

        assertEquals(ErrorCode.SLOT_FULL, result.code());
        verify(errands, times(2)).findById(published.id());
    }

    private static Errand publishedErrand() {
        Errand errand = Errand.draft(10001L, 1L, 1001L, ErrandType.DELIVERY,
                "测试任务", Money.ofCents(100), 1);
        errand.publish(0L);
        return errand;
    }

    @Test
    @DisplayName("仲裁员抢单在任何下游调用前被拒绝")
    void arbitrator_cannot_grab() {
        var slot = mock(GrabSlotStore.class);
        var errands = mock(ErrandRepository.class);
        var errand = publishedErrand();
        when(errands.findById(errand.id())).thenReturn(Optional.of(errand));

        var result = service(slot, mock(GrabRecordRepository.class), errands,
                mock(GrabTransactionalStep.class)).grab(
                new GrabErrandService.Command(errand.id(), 9001L, "arbitrator-grab"));

        assertEquals(ErrorCode.ROLE_NOT_ALLOWED, result.code());
        verifyNoInteractions(slot);
    }

    @Test
    @DisplayName("数据库可抢但 Redis 仍记该用户在 grabbed 集合时清理陈旧快照")
    void stale_grabbed_snapshot_is_healed() {
        var slot = mock(GrabSlotStore.class);
        var errands = mock(ErrandRepository.class);
        var errand = publishedErrand();
        when(errands.findById(errand.id())).thenReturn(Optional.of(errand));
        when(slot.tryAcquire(errand.id(), 2001L, "stale-grabbed"))
                .thenReturn(SlotOutcome.ALREADY_GRABBED);
        when(slot.reservationPending(errand.id())).thenReturn(false);

        var result = service(slot, mock(GrabRecordRepository.class), errands,
                mock(GrabTransactionalStep.class)).grab(
                new GrabErrandService.Command(errand.id(), 2001L, "stale-grabbed"));

        assertEquals(ErrorCode.GRAB_CONFLICT, result.code());
        verify(slot).invalidate(errand.id());
    }

    private static GrabErrandService service(GrabSlotStore slot, GrabRecordRepository records,
                                            ErrandRepository errands, GrabTransactionalStep step) {
        return service(slot, records, errands, step, mock(TimeoutTransferService.class));
    }

    private static GrabErrandService service(GrabSlotStore slot, GrabRecordRepository records,
                                            ErrandRepository errands, GrabTransactionalStep step,
                                            TimeoutTransferService timeout) {
        var credit = mock(CreditRepository.class);
        when(credit.scoreOf(anyLong())).thenReturn(60);
        return new GrabErrandService(slot, records, new NoopCandidateQueue(), errands,
                step, new SnowflakeIdGenerator(1), timeout, mock(CacheEvictSupport.class),
                credit, new NoopErrandQueryPort(), 40, 5,
                new NoopRealtimeNotifier(), (id, runner) -> true, metrics());
    }

    private static GrabPhaseMetrics metrics() {
        return new GrabPhaseMetrics(new SimpleMeterRegistry());
    }

    private static final class RejectingRateLimiter implements GrabRateLimiter {
        int calls;

        @Override
        public boolean tryPass(long errandId, long runnerId) {
            calls++;
            return false;
        }
    }

    private static final class CountingCreditRepository implements CreditRepository {
        int scoreCalls;

        @Override
        public int scoreOf(long userId) {
            scoreCalls++;
            return 60;
        }

        @Override public Optional<CreditScore> find(long userId) { return Optional.empty(); }
        @Override public boolean applyEvent(CreditEvent event) { return false; }
        @Override public List<CreditEvent> recentEvents(long userId, int days, int limit) { return List.of(); }
        @Override public int calibrateScores(int windowDays, int limit) { return 0; }
    }

    private static final class CountingGrabSlotPort implements GrabSlotStore {
        int tryAcquireCalls;

        @Override
        public SlotOutcome tryAcquire(long errandId, long runnerId, String requestId) {
            tryAcquireCalls++;
            return SlotOutcome.SLOT_MISSING;
        }

        @Override public void rollback(long errandId, long runnerId, String requestId) {}
        @Override public void invalidate(long errandId) {}
        @Override public boolean reservationPending(long errandId) { return false; }
        @Override public void initSlot(long errandId, int slotTotal, long ttlSeconds) {}
        @Override public long remainingSlot(long errandId) { return 0; }
    }

    private static final class NoopCandidateQueue implements CandidateQueue {
        @Override public long offer(long errandId, long runnerId, double score) { return 0; }
        @Override public Optional<Candidate> pollBest(long errandId) { return Optional.empty(); }
        @Override public void acknowledge(long errandId, Candidate candidate) {}
        @Override public void release(long errandId, Candidate candidate) {}
        @Override public long size(long errandId) { return 0; }
        @Override public void clear(long errandId) {}
    }

    private static final class EmptyGrabRecordRepository implements GrabRecordRepository {
        @Override public void insert(GrabRecord record) {}
        @Override public int countGrabbed(long campusId, long errandId) { return 0; }
        @Override public Optional<com.peergrab.core.model.grab.GrabRecord> findGrabbedByRequestId(
                long campusId, long errandId, String requestId, int round) {
            return Optional.empty();
        }
    }

    private static final class EmptyErrandRepository implements ErrandRepository {
        private final Errand errand;

        EmptyErrandRepository() { this(null); }
        EmptyErrandRepository(Errand errand) { this.errand = errand; }

        @Override public void insert(Errand errand) {}
        @Override public Optional<Errand> findById(long errandId) { return Optional.ofNullable(errand); }
        @Override public int casLockForRunner(long errandId, long runnerId, long expectedVersion) { return 0; }
        @Override public int casPublish(long errandId, long expectedVersion) { return 0; }
        @Override public void appendStatusLog(long errandId, ErrandStatus from, ErrandStatus to, int round, long operatorId) {}
        @Override public int casAccept(long errandId, long runnerId, long expectedVersion) { return 0; }
        @Override public int casTransferToNext(long errandId, long nextRunnerId, long expectedVersion, int expectedRound) { return 0; }
        @Override public int casRevertToPublished(long errandId, long expectedVersion, int expectedRound) { return 0; }
        @Override public List<Errand> findConfirmTimeout(long timeoutSeconds, int limit) { return List.of(); }
        @Override public int casPickUp(long errandId, long runnerId, long expectedVersion) { return 0; }
        @Override public int casDeliver(long errandId, long runnerId, long expectedVersion) { return 0; }
        @Override public int casSettle(long errandId, long expectedVersion) { return 0; }
        @Override public int casAutoSettle(long errandId, long expectedVersion) { return 0; }
        @Override public boolean confirmTimeoutDue(long errandId, int expectedRound) { return false; }
        @Override public int casRefundFromDispute(long errandId, long expectedVersion) { return 0; }
        @Override public int casCancel(long errandId, long expectedVersion) { return 0; }
        @Override public int casDispute(long errandId, long expectedVersion) { return 0; }
        @Override public int casSettleFromDispute(long errandId, long expectedVersion) { return 0; }
        @Override public List<Errand> findAutoSettleDue(long autoSettleSeconds, int limit) { return List.of(); }
        @Override public List<Errand> findAutoSettleDueAfter(long autoSettleSeconds, java.time.Instant afterAt, long afterId, int limit) { return List.of(); }
        @Override public List<Errand> findConfirmTimeoutAfter(long timeoutSeconds, java.time.Instant afterAt, long afterId, int limit) { return List.of(); }
    }

    private static final class NoopErrandQueryPort implements ErrandQueryRepository {
        @Override public List<Errand> list(long campusId, String status, int page, int size) { return List.of(); }
        @Override public List<CursorItem> listByCursor(long campusId, String status, java.time.Instant beforeCreatedAt, Long beforeId, int size) { return List.of(); }
        @Override public List<Errand> listByPublisher(long publisherId, int page, int size) { return List.of(); }
        @Override public List<Errand> listByRunner(long runnerId, int page, int size) { return List.of(); }
        @Override public List<ErrandStatusChange> statusLog(long campusId, long errandId) { return List.of(); }
        @Override public List<Long> sampleIds(int limit) { return List.of(); }
        @Override public List<Long> scanIdsAfter(long afterId, int limit) { return List.of(); }
        @Override public int countOngoingByRunner(long runnerId) { return 0; }
    }

    private static final class NoopRealtimeNotifier implements RealtimeNotifier {
        @Override public void errandStatusChanged(long errandId, long publisherId, Long grabberId, String status, int round) {}
        @Override public void notificationArrived(long userId, long errandId, String type, String content) {}
        @Override public void creditChanged(long userId, int newScore, int delta, String reason) {}
    }
}
