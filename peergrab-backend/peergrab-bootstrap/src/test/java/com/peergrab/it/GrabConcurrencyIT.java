package com.peergrab.it;

import com.peergrab.core.service.trade.GrabErrandService;
import com.peergrab.core.service.trade.PublishErrandService;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.integration.grab.GrabSlotStore;
import com.peergrab.shared.ErrorCode;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 抢单并发正确性集成测试——一期最重要的测试。
 *
 * 验证四条不变式（架构文档 6.1）：
 *   INV-1 抢中人数 <= 名额数（不超卖）
 *   INV-2 同一用户最多占一个名额（不刷单）
 *   INV-3 重复请求只生效一次（幂等）
 *   INV-4 抢单失败者进候选队列
 */
@SpringBootTest(properties = {"peergrab.credit.max-ongoing=10000", "peergrab.candidate.store=redis"})
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class GrabConcurrencyIT {

    @Autowired PublishErrandService publishService;
    @Autowired GrabErrandService grabService;
    @Autowired ErrandRepository errandRepository;
    @Autowired GrabSlotStore grabSlotStore;
    @Autowired JdbcTemplate jdbc;

    private static BenchRun run;
    private static String spikeSummary = "{}";
    private static boolean failed;

    @org.junit.jupiter.api.extension.RegisterExtension
    static final org.junit.jupiter.api.extension.TestWatcher RECORD_VERDICT =
            new org.junit.jupiter.api.extension.TestWatcher() {
                @Override
                public void testFailed(org.junit.jupiter.api.extension.ExtensionContext context, Throwable cause) {
                    failed = true;
                }

                @Override
                public void testAborted(org.junit.jupiter.api.extension.ExtensionContext context, Throwable cause) {
                    failed = true;
                }
            };

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
        run = BenchRun.start("IT-GRAB");
    }

    @AfterAll
    static void finishRun() {
        if (run != null) {
            run.finish(failed || spikeSummary.equals("{}") ? "FAIL" : "PASS", spikeSummary);
            run.close();
        }
    }

    @BeforeEach
    void resetPublisherBalance() {
        // 每个用例前把发单人余额恢复到 1000 元，避免用例间相互影响
        jdbc.update("UPDATE wallet_account SET available = 100000, frozen = 0 WHERE owner_id = 1001 AND owner_type = 'USER'");
        jdbc.update("DELETE FROM credit_event WHERE user_id BETWEEN 2001 AND 6000");
        jdbc.update("DELETE FROM credit_score WHERE user_id BETWEEN 2001 AND 6000");
    }

    private long publishOneSlotErrand() {
        var result = publishService.publish(new PublishErrandService.Command(
                1L, 1001L, ErrandType.DELIVERY, "bench_取快递到3号楼", 800L, 1));
        assertEquals(ErrandStatus.PUBLISHED, result.status());
        run.track(result.errandId());
        return result.errandId();
    }

    @Test
    @DisplayName("INV-1：2000 并发抢 1 个名额，有且只有 1 人成功，零超卖")
    void spike_2000_concurrent_only_one_wins() throws Exception {
        long errandId = publishOneSlotErrand();
        int concurrency = 2000;

        AtomicInteger success = new AtomicInteger();
        AtomicInteger slotFull = new AtomicInteger();
        AtomicInteger conflict = new AtomicInteger();
        AtomicInteger rateLimited = new AtomicInteger();
        var unexpected = new ConcurrentHashMap<String, Integer>();
        AtomicInteger systemErrors = new AtomicInteger();
        var firstException = new java.util.concurrent.atomic.AtomicReference<Exception>();
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch fire = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(concurrency);

        // 用虚拟线程承载 2000 个并发：抢单是 IO 密集型，虚拟线程能用很少的平台线程支撑
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < concurrency; i++) {
                long runnerId = 2001L + i;
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        // 所有线程在这里对齐，fire 一开闸就是真正的瞬时并发，
                        // 比"逐个启动线程"更接近秒杀式抢单，也更容易暴露并发 bug
                        fire.await();
                        var r = grabService.grab(new GrabErrandService.Command(
                                errandId, runnerId, UUID.randomUUID().toString(), 60));
                        if (r.grabbed()) {
                            success.incrementAndGet();
                        } else if (r.code() == ErrorCode.SLOT_FULL) {
                            slotFull.incrementAndGet();
                        } else if (r.code() == ErrorCode.GRAB_CONFLICT) {
                            conflict.incrementAndGet();
                        } else if (r.code() == ErrorCode.GRAB_RATE_LIMITED) {
                            rateLimited.incrementAndGet();
                        } else {
                            unexpected.merge(r.code().name(), 1, Integer::sum);
                        }
                    } catch (Exception e) {
                        systemErrors.incrementAndGet();
                        firstException.compareAndSet(null, e);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(ready.await(30, TimeUnit.SECONDS), "线程未在 30s 内就绪");
            fire.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS), "抢单未在 30s 内完成");
        }

        int counted = success.get() + slotFull.get() + conflict.get() + rateLimited.get()
                + systemErrors.get() + unexpected.values().stream().mapToInt(Integer::intValue).sum();
        spikeSummary = String.format(java.util.Locale.ROOT, """
                {"concurrency":%d,"success":%d,"slotFull":%d,"conflict":%d,"rateLimited":%d,"systemErrors":%d,"counted":%d}
                """, concurrency, success.get(), slotFull.get(), conflict.get(), rateLimited.get(), systemErrors.get(), counted);
        assertEquals(concurrency, counted);
        assertEquals(0, systemErrors.get(), () -> "首个系统异常 " + firstException.get());
        assertTrue(unexpected.isEmpty(), () -> "非预期响应 " + unexpected);

        // 校验一：应用层视角只有 1 人成功
        assertEquals(1, success.get(), "应用层成功数必须为 1，实际=" + success.get());

        // 校验二：数据库里抢中记录数 = 1（INV-1，防超卖的最终证据）
        Integer grabbed = jdbc.queryForObject(
                "SELECT COUNT(*) FROM grab_record WHERE errand_id = ? AND result = 'GRABBED'",
                Integer.class, errandId);
        assertEquals(1, grabbed, "数据库抢中记录数必须为 1（超卖检测）");

        // 校验三：没有用户占多个名额（INV-2）
        List<Map<String, Object>> dup = jdbc.queryForList("""
                SELECT runner_id, COUNT(*) c FROM grab_record
                 WHERE errand_id = ? AND result = 'GRABBED'
                 GROUP BY runner_id HAVING c > 1
                """, errandId);
        assertTrue(dup.isEmpty(), "存在用户占多个名额：" + dup);

        // 校验四：任务状态自洽
        var errand = errandRepository.findById(errandId).orElseThrow();
        assertEquals(ErrandStatus.LOCKED, errand.status());
        assertEquals(1, errand.slotTaken());
        assertNotNull(errand.grabberId());

        // 校验五：Redis 剩余名额与 DB 一致（检测名额泄漏）。
        // DB 兜底抢中会主动 invalidate 陈旧名额快照，此时 remaining=-1 表示
        // “快照缺失、以 DB 为准”，不是名额泄漏；DB 结果已在上方断言。
        long remaining = grabSlotStore.remainingSlot(errandId);
        long expectedRemaining = errand.slotTotal() - errand.slotTaken();
        assertTrue(remaining == expectedRemaining || remaining == -1L,
                "Redis 名额与 DB 不一致，可能发生名额泄漏：expected="
                        + expectedRemaining + " actual=" + remaining);

        System.out.printf("[S1] 并发=%d 成功=%d 名额满=%d 冲突=%d 限流=%d 系统异常=%d 非预期=%s Redis剩余=%d%n",
                concurrency, success.get(), slotFull.get(), conflict.get(), rateLimited.get(), systemErrors.get(), unexpected, remaining);
    }

    @Test
    @DisplayName("INV-3：同一 requestId 重复提交只生效一次（幂等）")
    void duplicate_request_is_idempotent() {
        long errandId = publishOneSlotErrand();
        String requestId = UUID.randomUUID().toString();

        var first = grabService.grab(new GrabErrandService.Command(errandId, 3001L, requestId, 60));
        var second = grabService.grab(new GrabErrandService.Command(errandId, 3001L, requestId, 60));

        assertTrue(first.grabbed(), "首次抢单应成功");
        assertTrue(second.grabbed(), "重复请求应返回首次的成功结果");

        Integer grabbed = jdbc.queryForObject(
                "SELECT COUNT(*) FROM grab_record WHERE errand_id = ? AND result = 'GRABBED'",
                Integer.class, errandId);
        assertEquals(1, grabbed, "重复请求不能产生第二条抢中记录");
    }

    @Test
    @DisplayName("同一 requestId 跨用户重放不能取得他人的成功结果")
    void request_id_cannot_be_replayed_by_another_runner() {
        long errandId = publishOneSlotErrand();
        String requestId = UUID.randomUUID().toString();
        assertTrue(grabService.grab(new GrabErrandService.Command(errandId, 3001L, requestId)).grabbed());

        var replay = grabService.grab(new GrabErrandService.Command(errandId, 3002L, requestId));
        assertFalse(replay.grabbed());
        assertEquals(ErrorCode.DUPLICATE_REQUEST, replay.code());
    }

    @Test
    @DisplayName("Redis 名额键丢失时开放任务仍能由数据库 CAS 抢中")
    void missing_redis_slot_falls_back_to_database_cas() {
        long errandId = publishOneSlotErrand();
        grabSlotStore.invalidate(errandId);
        assertEquals(-1L, grabSlotStore.remainingSlot(errandId));

        var first = grabService.grab(new GrabErrandService.Command(
                errandId, 3001L, UUID.randomUUID().toString()));
        var second = grabService.grab(new GrabErrandService.Command(
                errandId, 3002L, UUID.randomUUID().toString()));

        assertTrue(first.grabbed());
        assertFalse(second.grabbed());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM grab_record WHERE errand_id = ? AND result = 'GRABBED'",
                Integer.class, errandId));
    }

    @Test
    @DisplayName("INV-2：同一用户换 requestId 再抢，被 ALREADY_GRABBED 拦住")
    void same_user_cannot_grab_twice() {
        var result = publishService.publish(new PublishErrandService.Command(
                1L, 1001L, ErrandType.BUY, "bench_单名额重抢", 1000L, 1));
        long errandId = result.errandId();
        run.track(errandId);

        var first = grabService.grab(new GrabErrandService.Command(
                errandId, 4001L, UUID.randomUUID().toString(), 60));
        var second = grabService.grab(new GrabErrandService.Command(
                errandId, 4001L, UUID.randomUUID().toString(), 60));

        assertTrue(first.grabbed());
        assertFalse(second.grabbed());
        assertEquals(ErrorCode.ALREADY_GRABBED, second.code());
    }

    @Test
    @DisplayName("INV-4：抢单失败者进入候选队列")
    void losers_enter_candidate_queue() {
        long errandId = publishOneSlotErrand();

        grabService.grab(new GrabErrandService.Command(errandId, 5001L, UUID.randomUUID().toString(), 60));
        var loser = grabService.grab(new GrabErrandService.Command(errandId, 5002L, UUID.randomUUID().toString(), 80));

        assertFalse(loser.grabbed());
        assertEquals(ErrorCode.SLOT_FULL, loser.code());
        assertNotNull(loser.candidateRank(), "失败者必须进候选队列");
        assertTrue(loser.candidateRank() >= 1);
    }
}
