package com.peergrab.core.integration.grab;

import com.peergrab.core.integration.grab.CandidateQueue;

import com.peergrab.shared.SnowflakeIdGenerator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 候选队列的数据库权威实现（V7 {@code candidate_offer}），Redis 只做可选加速。
 *
 * <p>与 Redis ZSET 版语义对齐：
 * <ul>
 *   <li>offer 幂等：同一候选人已有活跃记录（OFFERED/CLAIMED）时保留第一次的 priority；</li>
 *   <li>pollBest 用 {@code SELECT ... FOR UPDATE SKIP LOCKED} 领取最优候选并写租约，
 *       多 worker 并发不会领到同一条；过期租约先恢复为 OFFERED；</li>
 *   <li>ack / release 以 {@code claim_id} 做 token CAS，旧 worker 无法影响新租约；</li>
 *   <li>size 统计本任务全部活跃候选（跨轮次持久，与 Redis 单 key 语义一致）。</li>
 * </ul>
 * 候选行保留审计轨迹（ACKED/CANCELLED），由 worker 的保留期清理 job 删除。</p>
 */
@Repository
@ConditionalOnProperty(name = "peergrab.candidate.store", havingValue = "db", matchIfMissing = true)
public class JdbcCandidateQueueAdapter implements CandidateQueue {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final SnowflakeIdGenerator idGenerator;
    private final long leaseSeconds;

    @Autowired
    public JdbcCandidateQueueAdapter(JdbcTemplate jdbc,
                                     TransactionTemplate transactionTemplate,
                                     SnowflakeIdGenerator idGenerator,
                                     @Value("${peergrab.candidate.lease-seconds:30}") long leaseSeconds) {
        this.jdbc = jdbc;
        this.transactionTemplate = transactionTemplate;
        this.idGenerator = idGenerator;
        this.leaseSeconds = Math.max(1, leaseSeconds);
    }

    private record ErrandScope(long campusId, int round) {}

    /** Take the task row before any candidate row. Confirmation uses the same order. */
    private Optional<ErrandScope> lockedScope(long errandId) {
        List<ErrandScope> rows = jdbc.query(
                "SELECT campus_id, round FROM errand WHERE id = ? AND status = 'LOCKED' FOR UPDATE",
                (rs, n) -> new ErrandScope(rs.getLong("campus_id"), rs.getInt("round")), errandId);
        return rows.stream().findFirst();
    }

    @Override
    public long offer(long errandId, long runnerId, double score) {
        Long offered = transactionTemplate.execute(status -> lockedScope(errandId)
                .map(scope -> offerLocked(errandId, runnerId, (long) score, scope)).orElse(0L));
        return offered == null ? 0 : offered;
    }

    private long offerLocked(long errandId, long runnerId, long priority, ErrandScope scope) {
        Integer active = jdbc.queryForObject("""
                SELECT COUNT(*) FROM candidate_offer
                 WHERE errand_id = ? AND runner_id = ? AND status IN ('OFFERED', 'CLAIMED')
                """, Integer.class, errandId, runnerId);
        if (active == null || active == 0) {
            // 同轮已 ACKED/CANCELLED/EXPIRED 的旧行可以重新生效（对应 Redis ack 后再次 ZADD）；
            // 活跃行不重复入队，保留第一次的 priority（Redis ZADD NX 语义）。
            int reactivated = jdbc.update("""
                    UPDATE candidate_offer
                       SET status = 'OFFERED', claim_id = NULL, lease_until = NULL, priority = ?
                     WHERE errand_id = ? AND runner_id = ? AND round = ?
                       AND status IN ('ACKED', 'CANCELLED', 'EXPIRED')
                    """, priority, errandId, runnerId, scope.round());
            if (reactivated == 0) {
                try {
                    jdbc.update("""
                            INSERT INTO candidate_offer
                                (id, campus_id, errand_id, runner_id, round, priority, status)
                            VALUES (?, ?, ?, ?, ?, ?, 'OFFERED')
                            """, idGenerator.nextId(), scope.campusId(), errandId, runnerId,
                            scope.round(), priority);
                } catch (DuplicateKeyException ignored) {
                    // 并发同轮重复入队：uk_candidate_round_runner 生效。
                }
            }
        }
        return size(errandId);
    }

    @Override
    public Optional<Candidate> pollBest(long errandId) {
        return transactionTemplate.execute(status -> {
            // 进程崩溃/超时不会丢候选：过期租约先恢复，priority 原样保留。
            jdbc.update("""
                    UPDATE candidate_offer
                       SET status = 'OFFERED', claim_id = NULL, lease_until = NULL
                     WHERE errand_id = ? AND status = 'CLAIMED'
                       AND lease_until IS NOT NULL AND lease_until <= NOW(3)
                    """, errandId);
            List<Candidate> best = jdbc.query("""
                    SELECT runner_id, priority FROM candidate_offer
                     WHERE errand_id = ? AND status = 'OFFERED'
                     ORDER BY priority, id
                     LIMIT 1 FOR UPDATE SKIP LOCKED
                    """, (rs, n) -> new Candidate(rs.getLong("runner_id"),
                    rs.getLong("priority"), null), errandId);
            if (best.isEmpty()) {
                return Optional.empty();
            }
            Candidate row = best.get(0);
            String claimId = UUID.randomUUID().toString();
            int claimed = jdbc.update("""
                    UPDATE candidate_offer
                       SET status = 'CLAIMED', claim_id = ?,
                           lease_until = TIMESTAMPADD(SECOND, ?, NOW(3))
                     WHERE errand_id = ? AND runner_id = ? AND status = 'OFFERED'
                    """, claimId, leaseSeconds, errandId, row.runnerId());
            if (claimed != 1) {
                return Optional.empty();
            }
            return Optional.of(new Candidate(row.runnerId(), row.score(), claimId));
        });
    }

    @Override
    public void acknowledge(long errandId, Candidate candidate) {
        requireClaim(candidate);
        jdbc.update("""
                UPDATE candidate_offer
                   SET status = 'ACKED', claim_id = NULL, lease_until = NULL
                 WHERE errand_id = ? AND runner_id = ? AND status = 'CLAIMED' AND claim_id = ?
                """, errandId, candidate.runnerId(), candidate.claimId());
    }

    @Override
    public void release(long errandId, Candidate candidate) {
        requireClaim(candidate);
        jdbc.update("""
                UPDATE candidate_offer
                   SET status = 'OFFERED', claim_id = NULL, lease_until = NULL
                 WHERE errand_id = ? AND runner_id = ? AND status = 'CLAIMED' AND claim_id = ?
                """, errandId, candidate.runnerId(), candidate.claimId());
    }

    @Override
    public long size(long errandId) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM candidate_offer
                 WHERE errand_id = ? AND status IN ('OFFERED', 'CLAIMED')
                """, Long.class, errandId);
        return n == null ? 0L : n;
    }

    @Override
    public void clear(long errandId) {
        jdbc.update("""
                UPDATE candidate_offer SET status = 'CANCELLED', claim_id = NULL, lease_until = NULL
                 WHERE errand_id = ? AND status IN ('OFFERED', 'CLAIMED')
                """, errandId);
    }

    @Override
    public void clearInConfirmation(long errandId) {
        clear(errandId);
    }

    @Override
    public void clearAfterConfirm(long errandId) {
        // The database queue was cleared in the same transaction as confirmation.
    }

    private static void requireClaim(Candidate candidate) {
        if (candidate == null || candidate.claimId() == null || candidate.claimId().isBlank()) {
            throw new IllegalArgumentException("候选租约操作必须携带 claimId");
        }
    }
}
