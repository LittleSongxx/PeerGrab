package com.peergrab.core.integration.grab;

import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** DB 候选队列：优先级、租约、token CAS、过期恢复、清理（H2 MySQL 模式）。 */
class JdbcCandidateQueueAdapterTest {

    private JdbcTemplate jdbc;
    private JdbcCandidateQueueAdapter adapter;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:candidate_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE errand (id BIGINT PRIMARY KEY, campus_id BIGINT NOT NULL, round INT NOT NULL, status VARCHAR(16) NOT NULL)");
        jdbc.execute("INSERT INTO errand (id, campus_id, round, status) VALUES (1, 7, 0, 'LOCKED')");
        jdbc.execute("""
                CREATE TABLE candidate_offer (
                    id BIGINT PRIMARY KEY, campus_id BIGINT NOT NULL, errand_id BIGINT NOT NULL,
                    runner_id BIGINT NOT NULL, round INT NOT NULL, priority BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL DEFAULT 'OFFERED', claim_id VARCHAR(36),
                    lease_until TIMESTAMP(3), created_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP,
                    CONSTRAINT uk_candidate_round_runner UNIQUE (errand_id, round, runner_id))
                """);
        var template = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        adapter = new JdbcCandidateQueueAdapter(jdbc, template, new SnowflakeIdGenerator(0), 1L);
    }

    @Test
    @DisplayName("重复 offer 保留第一次优先级；pollBest 取 priority 最小者并返回租约 token")
    void offerKeepsFirstPriorityAndPollPicksBest() {
        assertEquals(1, adapter.offer(1L, 2001L, 100.0));
        assertEquals(1, adapter.offer(1L, 2001L, 50.0), "同一候选重复入队不改变优先级、不重复计数");
        assertEquals(2, adapter.offer(1L, 2002L, 10.0));

        var best = adapter.pollBest(1L).orElseThrow();
        assertEquals(2002L, best.runnerId());
        assertEquals(10.0, best.score());
        assertNotNull(best.claimId());

        // 2002 的租约有效，第二个 worker 只能领到下一个候选，不能重复领取 2002。
        var second = adapter.pollBest(1L).orElseThrow();
        assertEquals(2001L, second.runnerId(), "有效租约不能被第二个 worker 重复领取");
        assertNotEquals(best.claimId(), second.claimId());
        assertEquals(2, adapter.size(1L), "已领取 + 未领取都算活跃候选");
        adapter.acknowledge(1L, best);
        adapter.acknowledge(1L, second);
        assertEquals(0, adapter.size(1L));
    }

    @Test
    @DisplayName("租约过期后按原 priority 恢复，旧 token 不能 ack/release 新租约")
    void expiredLeaseRecoversAndStaleTokenIsRejected() throws Exception {
        adapter.offer(1L, 2001L, 100.0);
        var first = adapter.pollBest(1L).orElseThrow();
        Thread.sleep(1_300); // lease=1s

        var second = adapter.pollBest(1L).orElseThrow();
        assertEquals(first.runnerId(), second.runnerId());
        assertEquals(first.score(), second.score(), "恢复后保留原排队优先级");
        assertNotEquals(first.claimId(), second.claimId());

        adapter.acknowledge(1L, first);
        assertEquals(1, adapter.size(1L), "旧 worker 不能删除新租约");
        adapter.acknowledge(1L, second);
        assertEquals(0, adapter.size(1L));
    }

    @Test
    @DisplayName("release 保留优先级重新入队；clear 取消活跃候选；同轮可重新 offer")
    void releaseClearAndReoffer() {
        adapter.offer(1L, 2001L, 100.0);
        var first = adapter.pollBest(1L).orElseThrow();
        adapter.release(1L, first);
        assertEquals(1, adapter.size(1L));
        var again = adapter.pollBest(1L).orElseThrow();
        assertEquals(100.0, again.score(), "release 后保留原始分数");
        adapter.acknowledge(1L, again);

        adapter.clear(1L);
        assertEquals(0, adapter.size(1L));
        assertTrue(adapter.pollBest(1L).isEmpty());

        // 同轮 ACKED 行重新生效（对应 Redis ack 后再次入队），按新分数排队。
        assertEquals(1, adapter.offer(1L, 2001L, 55.0));
        var reactivated = adapter.pollBest(1L).orElseThrow();
        assertEquals(2001L, reactivated.runnerId());
        assertEquals(55.0, reactivated.score());
    }

    @Test
    @DisplayName("size 跨轮次统计活跃候选（与 Redis 单 key 语义一致）")
    void sizeCountsActiveRowsAcrossRounds() {
        jdbc.update("""
                INSERT INTO candidate_offer (id, campus_id, errand_id, runner_id, round, priority, status)
                VALUES (11, 7, 1, 2001, 0, 100, 'OFFERED')
                """);
        jdbc.update("""
                INSERT INTO candidate_offer (id, campus_id, errand_id, runner_id, round, priority, status, claim_id)
                VALUES (12, 7, 1, 2002, 1, 50, 'CLAIMED', 'claim-1')
                """);
        jdbc.update("""
                INSERT INTO candidate_offer (id, campus_id, errand_id, runner_id, round, priority, status)
                VALUES (13, 7, 1, 2003, 0, 30, 'CANCELLED')
                """);
        assertEquals(2, adapter.size(1L));
    }

    @Test
    @DisplayName("没有对应任务时拒绝 offer（持久队列依赖 errand 的 campus/round）")
    void offerRequiresExistingErrand() {
        assertEquals(0L, adapter.offer(999L, 2001L, 1.0));
        jdbc.update("UPDATE errand SET status = 'ACCEPTED' WHERE id = 1");
        assertEquals(0L, adapter.offer(1L, 2001L, 1.0));
        assertEquals(0L, adapter.size(1L));
    }
}
