package com.peergrab.core.service.trade;

import com.peergrab.shared.Result;

import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandQueryRepository;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.service.security.ActorRolePolicy;
import com.peergrab.core.service.security.StudentVerificationPolicy;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.core.model.grab.SlotOutcome;
import com.peergrab.core.integration.grab.CandidateQueue;
import com.peergrab.core.integration.ratelimit.GrabRateLimiter;
import com.peergrab.core.repository.grab.GrabRecordRepository;
import com.peergrab.core.integration.grab.GrabSlotStore;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.peergrab.core.service.trade.GrabPhaseMetrics.Stage.*;

/**
 * 抢单用例——整个项目的心脏。
 *
 * 四层防护（架构文档 6.3）：
 *   L1 限流         —— Redis 单任务令牌桶（跨实例共享），P7 引入
 *   L2 资格前置     —— 信用分门槛与在途任务数，P5 引入完整规则
 *   L3 Redis Lua    —— 原子判定：状态校验 + 名额扣减 + 抢中者写入 + 幂等去重
 *   L4 MySQL CAS    —— 最终裁决：状态与版本号双条件 + grab_record 双唯一索引
 *
 * 关键设计：L3 成功但 L4 失败时必须回滚 Redis 名额，否则名额永久泄漏。
 * 补偿动作放在事务外执行——事务已经回滚了，补偿是独立动作。
 */
@Service
public class GrabErrandService {

    private static final Logger log = LoggerFactory.getLogger(GrabErrandService.class);

    private final GrabSlotStore grabSlotStore;
    private final GrabRecordRepository grabRecordRepository;
    private final CandidateQueue candidateQueue;
    private final ErrandRepository errandRepository;
    private final GrabTransactionalStep transactionalStep;
    private final SnowflakeIdGenerator idGenerator;
    private final CacheEvictSupport cacheEvict;
    /** P2 起：抢中后要给抢中者一个确认窗口，超时则流转给候选人 */
    private final TimeoutTransferService timeoutTransferService;
    /** P5 起：资格校验读后端信用分，不再信任客户端传参 */
    private final CreditRepository creditRepository;
    private final ErrandQueryRepository errandQueryRepository;
    private final int minCreditScore;
    private final int maxOngoing;
    private final RealtimeNotifier notifier;
    private final GrabRateLimiter rateLimiter;
    private final GrabPhaseMetrics metrics;
    private final ActorRolePolicy rolePolicy;
    /** 极端热点下候选入队限流：每个任务每秒最多写 100 个候选，避免 2000 并发把 DB 候选表写爆。 */
    private static final int MAX_CANDIDATE_OFFERS_PER_SECOND = 100;
    private final ConcurrentHashMap<Long, CandidateOfferWindow> candidateOfferWindows = new ConcurrentHashMap<>();
    private final StudentVerificationPolicy verificationPolicy;
    private final java.util.concurrent.Semaphore capacity;

    @org.springframework.beans.factory.annotation.Autowired
    public GrabErrandService(GrabSlotStore grabSlotStore,
                             GrabRecordRepository grabRecordRepository,
                             CandidateQueue candidateQueue,
                             ErrandRepository errandRepository,
                             GrabTransactionalStep transactionalStep,
                             SnowflakeIdGenerator idGenerator,
                             TimeoutTransferService timeoutTransferService,
                              CacheEvictSupport cacheEvict,
                              CreditRepository creditRepository,
                              ErrandQueryRepository errandQueryRepository,
                              @org.springframework.beans.factory.annotation.Value("${peergrab.credit.min-score:40}") int minCreditScore,
                              @org.springframework.beans.factory.annotation.Value("${peergrab.credit.max-ongoing:5}") int maxOngoing,
                              RealtimeNotifier notifier,
                              GrabRateLimiter rateLimiter,
                              GrabPhaseMetrics metrics,
                              ActorRolePolicy rolePolicy,
                              StudentVerificationPolicy verificationPolicy,
                              @org.springframework.beans.factory.annotation.Value("${peergrab.grab.max-in-flight:12}") int maxInFlight) {
        this.grabSlotStore = grabSlotStore;
        this.grabRecordRepository = grabRecordRepository;
        this.candidateQueue = candidateQueue;
        this.errandRepository = errandRepository;
        this.transactionalStep = transactionalStep;
        this.idGenerator = idGenerator;
        this.timeoutTransferService = timeoutTransferService;
        this.cacheEvict = cacheEvict;
        this.creditRepository = creditRepository;
        this.errandQueryRepository = errandQueryRepository;
        this.minCreditScore = minCreditScore;
        this.maxOngoing = maxOngoing;
        this.notifier = notifier;
        this.rateLimiter = rateLimiter;
        this.metrics = metrics;
        this.rolePolicy = rolePolicy;
        this.verificationPolicy = verificationPolicy;
        this.capacity = new java.util.concurrent.Semaphore(Math.max(1, maxInFlight));
    }

    /** 单测便捷构造：默认仲裁员 ID 与演示环境一致。 */
    GrabErrandService(GrabSlotStore grabSlotStore,
                      GrabRecordRepository grabRecordRepository,
                      CandidateQueue candidateQueue,
                      ErrandRepository errandRepository,
                      GrabTransactionalStep transactionalStep,
                      SnowflakeIdGenerator idGenerator,
                      TimeoutTransferService timeoutTransferService,
                      CacheEvictSupport cacheEvict,
                      CreditRepository creditRepository,
                      ErrandQueryRepository errandQueryRepository,
                      int minCreditScore,
                      int maxOngoing,
                      RealtimeNotifier notifier,
                      GrabRateLimiter rateLimiter,
                      GrabPhaseMetrics metrics) {
        this(grabSlotStore, grabRecordRepository, candidateQueue, errandRepository, transactionalStep,
                idGenerator, timeoutTransferService, cacheEvict, creditRepository, errandQueryRepository,
                minCreditScore, maxOngoing, notifier, rateLimiter, metrics, new ActorRolePolicy(9001L),
                StudentVerificationPolicy.allowAll(), 12);
    }

    /**
     * creditScore 参数自 P5 起被忽略：信用分改由后端从 credit_score 读取，
     * 客户端传的分值不可信（伪造高分就能绕过资格门槛、垄断流转机会）。
     * 保留该参数只为兼容既有调用，新代码请用三参构造器。
     */
    public record Command(long errandId, long runnerId, String requestId, int creditScore) {
        public Command(long errandId, long runnerId, String requestId) {
            this(errandId, runnerId, requestId, 0);
        }
    }

    /** candidateRank is a legacy API name: it is the queue's total size at enqueue, not the runner's sorted position. */
    public record Result(ErrorCode code, boolean grabbed, Long candidateRank) {
        static Result success() {
            return new Result(ErrorCode.OK, true, null);
        }
        static Result failed(ErrorCode code, Long rank) {
            return new Result(code, false, rank);
        }
    }

    public Result grab(Command cmd) {
        if (cmd.requestId() == null || cmd.requestId().isBlank() || cmd.requestId().length() > 128) {
            return Result.failed(ErrorCode.INVALID_ARGUMENT, null);
        }
        if (!capacity.tryAcquire()) {
            return Result.failed(ErrorCode.GRAB_RATE_LIMITED, null);
        }
        try {
            return grabAdmitted(cmd);
        } finally {
            capacity.release();
        }
    }

    private Result grabAdmitted(Command cmd) {
        // 管理员/仲裁员不能参与交易，否则可能成为自己案件的当事人。
        if (!rolePolicy.isTradable(cmd.runnerId())) {
            return Result.failed(ErrorCode.ROLE_NOT_ALLOWED, null);
        }

        // L1：热点任务限流。放在所有下游调用之前，避免过热任务继续消耗 Redis 与 DB。
        if (!metrics.time(RATE_LIMIT, () -> rateLimiter.tryPass(cmd.errandId(), cmd.runnerId()))) {
            return Result.failed(ErrorCode.GRAB_RATE_LIMITED, null);
        }

        // 发单人不能领取自己的任务。必须在 Lua 扣名额前拒绝，避免自抢后资金回流。
        Errand target = metrics.time(TASK_READ,
                () -> errandRepository.findById(cmd.errandId()).orElse(null));
        if (target == null) {
            return Result.failed(ErrorCode.ERRAND_NOT_FOUND, null);
        }
        if (mayHaveRecordedGrab(target)) {
            Result replay = persistedResult(target.campusId(), cmd, target.round());
            if (replay != null) return replay;
        }
        if (target.publisherId() == cmd.runnerId()) {
            return Result.failed(ErrorCode.SELF_GRAB_FORBIDDEN, null);
        }
        if (target.grabberId() != null && target.grabberId() == cmd.runnerId()) {
            return Result.failed(ErrorCode.ALREADY_GRABBED, null);
        }

        // L2：资格前置校验（P5 起读后端数据，不再信任客户端传的 creditScore）。
        // 放在 Lua 判定之前：没资格的人连名额裁决都不该参与，省 Redis 压力
        int score = metrics.time(CREDIT_READ, () -> creditRepository.scoreOf(cmd.runnerId()));
        if (score < minCreditScore) {
            return Result.failed(ErrorCode.CREDIT_TOO_LOW, null);
        }
        if (metrics.time(ONGOING_READ,
                () -> errandQueryRepository.countOngoingByRunner(cmd.runnerId())) >= maxOngoing) {
            return Result.failed(ErrorCode.TOO_MANY_ONGOING, null);
        }
        // L2 追加：学生认证。只对真实注册用户强制（压测/后门合成身份不在用户目录中）。
        if (!verificationPolicy.isEligible(cmd.runnerId())) {
            return Result.failed(ErrorCode.STUDENT_NOT_VERIFIED, null);
        }

        // 绝大多数同单争抢者到达时任务已锁定。复核一次数据库状态后直接入候选队列，
        // 省去必然满额的 Lua 和满额分支查询；若超时流程刚将任务重新开放，继续参与抢单。
        if (target.status() == ErrandStatus.LOCKED) {
            Errand current = metrics.time(TASK_READ,
                    () -> errandRepository.findById(cmd.errandId()).orElse(null));
            if (current == null) return Result.failed(ErrorCode.ERRAND_NOT_FOUND, null);
            if (current.status() != ErrandStatus.PUBLISHED) {
                return classifyUnavailable(cmd, score, current);
            }
            target = current;
        }

        // L3：Redis Lua 原子判定，减少后续竞争性数据库写入；前面的身份和资格校验已读数据库。
        SlotOutcome outcome;
        try {
            outcome = metrics.time(SLOT_RESERVE,
                    () -> grabSlotStore.tryAcquire(cmd.errandId(), cmd.runnerId(), cmd.requestId()));
        } catch (RuntimeException e) {
            // Redis 暂不可用时仍由 DB CAS 裁决，不能让开放任务永久失去抢单能力。
            log.warn("Redis 名额裁决不可用，走数据库 CAS errandId={}", cmd.errandId(), e);
            outcome = SlotOutcome.SLOT_MISSING;
        }

        switch (outcome) {
            case SLOT_FULL -> {
                // Redis 可能保存着回退前的 0；DB 仍开放时让 CAS 直接裁决。
                // 并发预占位尚未落库也可能短暂出现这个状态，CAS 仍保证不超卖。
                Errand current = metrics.time(TASK_READ,
                        () -> errandRepository.findById(cmd.errandId()).orElse(null));
                if (current == null || current.status() != ErrandStatus.PUBLISHED || !current.slotAvailable()) {
                    return classifyUnavailable(cmd, score, current);
                }
                try {
                    if (metrics.time(SLOT_PENDING,
                            () -> grabSlotStore.reservationPending(cmd.errandId()))) {
                        return Result.failed(ErrorCode.GRAB_CONFLICT, null);
                    }
                } catch (RuntimeException e) {
                    log.warn("Redis 预占位状态不可读，走数据库 CAS errandId={}", cmd.errandId(), e);
                }
                outcome = SlotOutcome.SLOT_MISSING;
            }
            case ALREADY_GRABBED -> {
                Errand current = metrics.time(TASK_READ,
                        () -> errandRepository.findById(cmd.errandId()).orElse(null));
                if (current != null && current.status() == ErrandStatus.PUBLISHED) {
                    // 数据库说任务可抢、Redis 却把这个用户记成"已抢"：典型是上次 Lua 预占后
                    // 进程崩溃、rollback 没执行。清掉陈旧快照，让下一次请求走数据库 CAS。
                    healStaleRedisReservation(cmd);
                    return Result.failed(ErrorCode.GRAB_CONFLICT, null);
                }
                return Result.failed(ErrorCode.ALREADY_GRABBED, null);
            }
            case DUPLICATE_REQUEST -> {
                // Redis 只有预占位，不能把尚未提交的请求回复为成功。
                Result committed = persistedResult(target.campusId(), cmd, target.round());
                if (committed == null) {
                    healStaleRedisReservation(cmd);
                    return Result.failed(ErrorCode.GRAB_CONFLICT, null);
                }
                return committed;
            }
            case REQUEST_ID_CONFLICT -> {
                return Result.failed(ErrorCode.DUPLICATE_REQUEST, null);
            }
            case ACQUIRED, SLOT_MISSING -> {
                // 名额键缺失时直接走 L4，不重建可能覆盖并发预占位的 Redis 快照。
            }
        }

        // L4：数据库 CAS 落库，最终裁决
        boolean reservedInRedis = outcome == SlotOutcome.ACQUIRED;
        try {
            Errand errand = metrics.time(TASK_READ,
                    () -> errandRepository.findById(cmd.errandId()).orElse(null));
            if (errand == null) {
                rollbackIfReserved(cmd, reservedInRedis);
                return Result.failed(ErrorCode.ERRAND_NOT_FOUND, null);
            }

            int seq = errand.slotTaken() + 1;
            GrabTransactionalStep.LockResult lockResult = metrics.time(DB_TRANSACTION,
                    () -> transactionalStep.lockAndRecord(
                            errand.campusId(), cmd.errandId(), cmd.runnerId(), errand.version(), seq, errand.round(),
                            idGenerator.nextId(), errand.status(), cmd.requestId()));
            if (lockResult == GrabTransactionalStep.LockResult.QUOTA_FULL) {
                Result committed = persistedResult(errand.campusId(), cmd, errand.round());
                if (committed != null) return committed;
                rollbackIfReserved(cmd, reservedInRedis);
                return Result.failed(ErrorCode.TOO_MANY_ONGOING, null);
            }
            if (lockResult != GrabTransactionalStep.LockResult.GRABBED) {
                Result committed = persistedResult(errand.campusId(), cmd, errand.round());
                if (committed != null) return committed;
                rollbackIfReserved(cmd, reservedInRedis);
                return classifyUnavailable(cmd, score);
            }
            metrics.time(POST_COMMIT, () -> afterCommittedGrab(cmd, errand, reservedInRedis));
            return Result.success();
        } catch (RuntimeException e) {
            // 提交结果不明时先查数据库；只有确认未落库才撤销 Redis 预占位。
            try {
                Result committed = persistedResult(target.campusId(), cmd, target.round());
                if (committed != null) return committed;
                rollbackIfReserved(cmd, reservedInRedis);
            } catch (RuntimeException readFailure) {
                log.warn("抢单结果暂无法确认，保留 Redis 预占位待重试 errandId={}", cmd.errandId(), readFailure);
            }
            log.warn("抢单落库异常 errandId={} runnerId={}", cmd.errandId(), cmd.runnerId(), e);
            return Result.failed(ErrorCode.INTERNAL_ERROR, null);
        }
    }

    private Result persistedResult(long campusId, Command cmd, int round) {
        var holder = metrics.time(REPLAY_READ,
                () -> grabRecordRepository.findGrabbedByRequestId(
                        campusId, cmd.errandId(), cmd.requestId(), round));
        if (holder.isEmpty()) return null;
        var record = holder.get();
        if (record.round() != round) return null;
        return record.runnerId() == cmd.runnerId()
                ? Result.success() : Result.failed(ErrorCode.DUPLICATE_REQUEST, null);
    }

    private boolean mayHaveRecordedGrab(Errand errand) {
        // 首次发布且尚未锁定的任务不可能已有成功抢单记录，省掉热点首轮的一次 DB 查询。
        return errand.status() != ErrandStatus.PUBLISHED || errand.round() > 0;
    }

    /**
     * DB 已开放但 Redis 快照仍认为该请求/该用户在途时，丢弃陈旧快照。
     * 只在没有活跃 pending 预占时执行，避免擦掉别的请求正在进行的落库窗口。
     */
    private void healStaleRedisReservation(Command cmd) {
        try {
            if (grabSlotStore.reservationPending(cmd.errandId())) return;
            grabSlotStore.invalidate(cmd.errandId());
        } catch (RuntimeException e) {
            log.warn("陈旧名额快照清理失败，后续走数据库 CAS errandId={}", cmd.errandId(), e);
        }
    }

    private void rollbackIfReserved(Command cmd, boolean reserved) {
        if (!reserved) return;
        try {
            metrics.time(SLOT_ROLLBACK,
                    () -> grabSlotStore.rollback(cmd.errandId(), cmd.runnerId(), cmd.requestId()));
        } catch (RuntimeException e) {
            log.warn("Redis 名额补偿失败 errandId={} runnerId={}", cmd.errandId(), cmd.runnerId(), e);
        }
    }

    private Result classifyUnavailable(Command cmd, int credit) {
        Errand current = metrics.time(TASK_READ,
                () -> errandRepository.findById(cmd.errandId()).orElse(null));
        return classifyUnavailable(cmd, credit, current);
    }

    private Result classifyUnavailable(Command cmd, int credit, Errand current) {
        if (current == null) return Result.failed(ErrorCode.ERRAND_NOT_FOUND, null);
        if (current.grabberId() != null && current.grabberId() == cmd.runnerId()) {
            return Result.failed(ErrorCode.ALREADY_GRABBED, null);
        }
        if (current.status() == ErrandStatus.LOCKED) {
            if (!allowCandidateOffer(cmd.errandId())) {
                return Result.failed(ErrorCode.SLOT_FULL, null);
            }
            try {
                return Result.failed(ErrorCode.SLOT_FULL,
                        metrics.time(CANDIDATE_OFFER, () -> enqueueCandidate(cmd, credit)));
            } catch (RuntimeException e) {
                log.warn("候选排队失败 errandId={} runnerId={}", cmd.errandId(), cmd.runnerId(), e);
                return Result.failed(ErrorCode.SLOT_FULL, null);
            }
        }
        return Result.failed(current.status() == ErrandStatus.PUBLISHED
                ? ErrorCode.GRAB_CONFLICT : ErrorCode.ERRAND_NOT_GRABBABLE, null);
    }

    private boolean allowCandidateOffer(long errandId) {
        long second = System.currentTimeMillis() / 1000;
        CandidateOfferWindow window = candidateOfferWindows.compute(errandId, (id, old) ->
                old == null || old.second != second ? new CandidateOfferWindow(second) : old);
        int used = window.count.getAndIncrement();
        if (candidateOfferWindows.size() > 10_000) {
            candidateOfferWindows.entrySet().removeIf(e -> e.getValue().second < second - 60);
        }
        return used < MAX_CANDIDATE_OFFERS_PER_SECOND;
    }

    private static final class CandidateOfferWindow {
        private final long second;
        private final AtomicInteger count = new AtomicInteger();
        private CandidateOfferWindow(long second) { this.second = second; }
    }

    private void afterCommittedGrab(Command cmd, Errand previous, boolean reservedInRedis) {
        if (!reservedInRedis) {
            try {
                // DB 兜底抢中后丢弃可能陈旧的 Redis 名额，避免后续请求继续预占位。
                grabSlotStore.invalidate(cmd.errandId());
            } catch (RuntimeException e) {
                log.warn("抢单已提交，Redis 名额快照失效失败 errandId={}", cmd.errandId(), e);
            }
        }
        try {
            timeoutTransferService.scheduleFirstTimeout(cmd.errandId(), previous.round(), previous.version() + 1);
        } catch (RuntimeException e) {
            // Worker 的超时扫描仍可兜底；数据库抢中事实不能因此被误报为失败。
            log.warn("抢单已提交，首轮超时消息登记失败 errandId={}", cmd.errandId(), e);
        }
        try {
            cacheEvict.evictAfterCommit(cmd.errandId());
        } catch (RuntimeException e) {
            log.warn("抢单已提交，详情缓存失效失败 errandId={}", cmd.errandId(), e);
        }
        try {
            Errand current = errandRepository.findById(cmd.errandId()).orElse(null);
            if (current != null) {
                notifier.errandStatusChanged(current.id(), current.publisherId(), current.grabberId(),
                        current.status().name(), current.round());
            }
        } catch (RuntimeException e) {
            log.warn("抢单已提交，实时通知失败 errandId={}", cmd.errandId(), e);
        }
    }

    /**
     * 抢单失败者进候选队列，为 P2 的超时流转做准备。
     * score 越小越优先：用时间戳减去信用分加权，让高信用用户略微占先，
     * 加权上限避免高信用用户完全垄断流转机会。
     */
    private Long enqueueCandidate(Command cmd, int credit) {
        // 使用本次资格校验已读取的信用分快照，避免热点失败请求重复查库。
        // 候选人真正流转时会再次校验资格；排队分数不承诺反映后续信用分变化。
        double creditBonus = Math.min(credit, 100) * 10.0;
        double score = System.currentTimeMillis() - creditBonus;
        return candidateQueue.offer(cmd.errandId(), cmd.runnerId(), score);
    }
}
