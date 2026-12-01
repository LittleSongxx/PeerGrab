package com.peergrab.core.service.trade;

import com.peergrab.core.service.security.ActorRolePolicy;
import com.peergrab.core.service.security.StudentVerificationPolicy;
import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.repository.errand.ErrandQueryRepository;
import com.peergrab.core.integration.grab.CandidateQueue;
import com.peergrab.core.integration.grab.GrabSlotStore;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * 确认超时自动流转：抢中者限时未确认，任务转给候选队列下一位；候选空则回退重新开放。
 *
 * 幂等三件套（架构文档 7.4）：
 *   1. version CAS —— 任务被任何操作改动过，旧消息的 CAS 必然失败
 *   2. round 轮次校验 —— 区分"消息是第几轮发出的"，防 A→B→A 轮回时旧消息误判
 *   3. local_message.msg_key 唯一索引 —— 同一轮的消息只登记一次
 *
 * 消息一定会重复投递（MQ 语义是 at-least-once），所以每个动作都必须可重复执行。
 *
 * 本类刻意不加 @Transactional：Redis 操作不受数据库事务保护，
 * 把它们圈进事务只会拉长事务、放大锁竞争。事务边界收在 TimeoutTransferStep 里。
 */
@Service
public class TimeoutTransferService {

    private static final Logger log = LoggerFactory.getLogger(TimeoutTransferService.class);

    private final ErrandRepository errandRepository;
    private final CandidateQueue candidateQueue;
    private final GrabSlotStore grabSlotStore;
    private final TimeoutMessageDispatcher messageDispatcher;
    private final TimeoutTransferStep step;
    private final CacheEvictSupport cacheEvict;
    private final CreditRepository creditRepository;
    private final ErrandQueryRepository errandQueryRepository;
    private final int minCreditScore;
    private final int maxOngoing;
    /**
     * 最大流转轮次。
     *
     * 没有这个上限会出问题：一个爆款任务如果有 1999 个候选人，就会流转 1999 轮，
     * 每轮 5 分钟等于 7 天都结束不了，worker 一直在为它做无用功。
     * 实测中确实出现过 round 涨到 20+ 仍在继续的情况。
     * 达到上限后直接回退 PUBLISHED 让所有人重新抢，比继续挨个试更合理。
     */
    private final int maxTransferRounds;
    private final RealtimeNotifier notifier;
    private final ActorRolePolicy rolePolicy;
    private final StudentVerificationPolicy verification;
    private static final int MAX_CANDIDATES_PER_ATTEMPT = 32;

    @org.springframework.beans.factory.annotation.Autowired
    public TimeoutTransferService(ErrandRepository errandRepository,
                                  CandidateQueue candidateQueue,
                                  GrabSlotStore grabSlotStore,
                                  TimeoutMessageDispatcher messageDispatcher,
                                  TimeoutTransferStep step,
                                  CacheEvictSupport cacheEvict,
                                  CreditRepository creditRepository,
                                  ErrandQueryRepository errandQueryRepository,
                                  @Value("${peergrab.credit.min-score:40}") int minCreditScore,
                                  @Value("${peergrab.credit.max-ongoing:5}") int maxOngoing,
                                  @Value("${peergrab.timeout.max-transfer-rounds:5}") int maxTransferRounds,
                                  RealtimeNotifier notifier,
                                  ActorRolePolicy rolePolicy, StudentVerificationPolicy verification) {
        this.errandRepository = errandRepository;
        this.candidateQueue = candidateQueue;
        this.grabSlotStore = grabSlotStore;
        this.messageDispatcher = messageDispatcher;
        this.step = step;
        this.cacheEvict = cacheEvict;
        this.creditRepository = creditRepository;
        this.errandQueryRepository = errandQueryRepository;
        this.minCreditScore = minCreditScore;
        this.maxOngoing = maxOngoing;
        this.maxTransferRounds = maxTransferRounds;
        this.notifier = notifier;
        this.rolePolicy = rolePolicy;
        this.verification = verification;
    }

    /** 单测便捷构造：默认使用空实时通知实现。 */
    TimeoutTransferService(ErrandRepository errandRepository,
                           CandidateQueue candidateQueue,
                           GrabSlotStore grabSlotStore,
                           TimeoutMessageDispatcher messageDispatcher,
                           TimeoutTransferStep step,
                           CacheEvictSupport cacheEvict,
                           CreditRepository creditRepository,
                           ErrandQueryRepository errandQueryRepository,
                           int minCreditScore,
                           int maxOngoing,
                           int maxTransferRounds) {
        this(errandRepository, candidateQueue, grabSlotStore, messageDispatcher, step, cacheEvict,
                creditRepository, errandQueryRepository, minCreditScore, maxOngoing, maxTransferRounds,
                new RealtimeNotifier() {
                    @Override public void errandStatusChanged(long errandId, long publisherId, Long grabberId,
                                                              String status, int round) { }
                    @Override public void notificationArrived(long userId, long errandId, String type,
                                                              String content) { }
                    @Override public void creditChanged(long userId, int newScore, int delta, String reason) { }
                },
                new ActorRolePolicy(9001L), StudentVerificationPolicy.allowAll());
    }

    public enum Outcome {
        /** 已流转给下一位候选人 */
        TRANSFERRED,
        /** 候选队列空，任务回退重新开放 */
        REVERTED,
        /** 消息已失效：任务已确认、已被处理或轮次不匹配（幂等生效） */
        SKIPPED
    }

    /**
     * 处理一条超时消息。
     *
     * @param expectedRound 消息携带的轮次，与当前 round 不符即判定为旧消息
     */
    public Outcome handleTimeout(long errandId, int expectedRound) {
        Errand errand = errandRepository.findById(errandId).orElse(null);
        if (errand == null) {
            return Outcome.SKIPPED;
        }
        // 幂等第二件：状态或轮次不匹配，说明任务已被确认/已流转过，这条是旧消息
        if (errand.status() != ErrandStatus.LOCKED || errand.round() != expectedRound) {
            log.debug("超时消息已失效 errandId={} status={} round={} expectedRound={}",
                    errandId, errand.status(), errand.round(), expectedRound);
            return Outcome.SKIPPED;
        }

        // 消息只负责唤醒。先用数据库时钟检查，避免早到消息提前领取候选；
        // 后续 transfer/revert 的条件 UPDATE 还会在同一事务中复核。
        if (!errandRepository.confirmTimeoutDue(errandId, expectedRound)) {
            return Outcome.SKIPPED;
        }

        // 超过连续递补上限：不再逐个试候选人，直接回退让所有人重新抢。
        // 计数在回退时归零，回退后重新抢单的任务仍可正常递补候选。
        if (errand.transferCount() >= maxTransferRounds) {
            log.info("连续递补次数已达上限 errandId={} transferCount={} max={}，回退重新开放",
                    errandId, errand.transferCount(), maxTransferRounds);
            return revertAndReturnSlot(errand);
        }

        for (int inspected = 0; inspected < MAX_CANDIDATES_PER_ATTEMPT; inspected++) {
            Optional<CandidateQueue.Candidate> next = candidateQueue.pollBest(errandId);
            if (next.isEmpty()) break;
            var candidate = next.get();
            long nextRunner = candidate.runnerId();
            // 入队时的资格只是快照；轮到候选人时须再次验证。
            boolean eligible;
            try {
                eligible = nextRunner != errand.publisherId()
                        && (errand.grabberId() == null || nextRunner != errand.grabberId())
                        && rolePolicy.isCurrentlyTradable(nextRunner)
                        && verification.isCurrentlyEligible(nextRunner)
                        && creditRepository.scoreOf(nextRunner) >= minCreditScore
                        && errandQueryRepository.countOngoingByRunner(nextRunner) < maxOngoing;
            } catch (RuntimeException e) {
                // 释放当前租约；即使 Redis 也失败，租约到期仍会重新入队。
                releaseCandidate(errandId, candidate);
                throw e;
            }
            if (!eligible) {
                log.info("候选人已不符合流转资格 errandId={} runnerId={}", errandId, nextRunner);
                candidateQueue.acknowledge(errandId, candidate);
                continue;
            }
            TimeoutTransferStep.StepResult result;
            try {
                result = step.transfer(errand, nextRunner);
            } catch (RuntimeException e) {
                releaseCandidate(errandId, candidate);
                throw e;
            }
            if (!result.applied()) {
                if (result.quotaFull()) {
                    // 预检查后又抢中别的任务；事务内额度裁决为准，继续找下一位。
                    log.info("候选人额度已满 errandId={} runnerId={}", errandId, nextRunner);
                    candidateQueue.acknowledge(errandId, candidate);
                    continue;
                }
                // CAS 失败：任务刚被确认或被别的消费者处理了。
                // 释放租约，按原 score 保留排队顺序。
                releaseCandidate(errandId, candidate);
                return Outcome.SKIPPED;
            }
            // DB 已提交；Redis 确认失败时租约最终会恢复，再次流转仍受状态 CAS 保护。
            try {
                candidateQueue.acknowledge(errandId, candidate);
            } catch (RuntimeException e) {
                log.warn("任务已流转但候选租约确认失败，待到期恢复 errandId={} runnerId={}",
                        errandId, nextRunner, e);
            }
            cacheEvict.evictAfterCommit(errandId);
            messageDispatcher.dispatch(result.pendingSend());
            notifyRealtime(() -> {
                notifier.errandStatusChanged(errandId, errand.publisherId(), nextRunner,
                        ErrandStatus.LOCKED.name(), expectedRound + 1);
                notifier.notificationArrived(nextRunner, errandId, "TRANSFERRED",
                        "任务已递补给你，请在确认时限内接单");
            });
            log.info("任务已流转 errandId={} round={} -> nextRunner={}",
                    errandId, expectedRound + 1, nextRunner);
            return Outcome.TRANSFERRED;
        }

        // 别的 worker 正持有候选租约时不可回退；扫描任务会在租约到期后重试。
        if (candidateQueue.size(errandId) > 0) {
            return Outcome.SKIPPED;
        }
        log.info("候选队列为空，任务回退重新开放 errandId={}", errandId);
        return revertAndReturnSlot(errand);
    }

    private void releaseCandidate(long errandId, CandidateQueue.Candidate candidate) {
        try {
            candidateQueue.release(errandId, candidate);
        } catch (RuntimeException e) {
            log.warn("候选租约释放失败，待到期恢复 errandId={} runnerId={}",
                    errandId, candidate.runnerId(), e);
        }
    }

    /** 回退到 PUBLISHED 后丢弃上一轮 Redis 快照，下次抢单由数据库 CAS 裁决。 */
    private Outcome revertAndReturnSlot(Errand errand) {
        var result = step.revert(errand);
        if (!result.applied()) {
            return Outcome.SKIPPED;
        }
        // Redis grabbed 集合可能还保存首轮持有人，不能按当前 grabber 做 SREM/INCR。
        // 失效失败也不影响 DB 真值：抢单时若 Redis 显示已满但 DB 开放会走 CAS 兜底。
        try {
            grabSlotStore.invalidate(errand.id());
        } catch (RuntimeException e) {
            log.warn("回退后 Redis 名额失效失败，后续由数据库 CAS 兜底 errandId={}", errand.id(), e);
        }
        // 重新开放后重建名额键：否则二次开放的热点任务会一直走 SLOT_MISSING→数据库 CAS，
        // 丢失 Redis 削峰能力（正确性仍由数据库保证）。
        try {
            grabSlotStore.initSlot(errand.id(), errand.slotTotal(), GrabSlotStore.DEFAULT_SLOT_TTL_SECONDS);
        } catch (RuntimeException e) {
            log.warn("回退后 Redis 名额重建失败，后续抢单走数据库 CAS errandId={}", errand.id(), e);
        }
        try {
            candidateQueue.clear(errand.id());
        } catch (RuntimeException e) {
            log.warn("回退后候选队列清理失败 errandId={}", errand.id(), e);
        }
        // 回退到 PUBLISHED、名额归还，详情缓存必须失效
        try {
            cacheEvict.evictAfterCommit(errand.id());
        } catch (RuntimeException e) {
            log.warn("任务已回退，详情缓存失效失败 errandId={}", errand.id(), e);
        }
        notifyRealtime(() -> {
            notifier.errandStatusChanged(errand.id(), errand.publisherId(), null,
                    ErrandStatus.PUBLISHED.name(), errand.round() + 1);
            notifier.notificationArrived(errand.publisherId(), errand.id(), "REVERTED",
                    "上一位跑腿未及时确认，任务已重新开放");
        });
        return Outcome.REVERTED;
    }

    /** 实时通知是体验优化：失败只告警，客户端仍会通过轮询看到已提交的状态。 */
    private void notifyRealtime(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("任务已流转/回退但实时推送失败，客户端将轮询同步", e);
        }
    }

    /** Commit has already saved the first timeout; also repairs records from older releases. */
    public void scheduleFirstTimeout(long errandId, int round, long version) {
        // enqueueTimeout commits PENDING first; MQ I/O stays off the request thread.
        var newlyRegistered = step.enqueueTimeout(errandId, round, version);
        messageDispatcher.dispatch(newlyRegistered != null ? newlyRegistered
                : step.currentTimeout(errandId, round, version));
    }

}
