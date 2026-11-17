package com.peergrab.core.service.trade;

import com.peergrab.shared.Result;

import com.peergrab.core.model.credit.CreditEventType;
import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.model.dispute.ArbitrationRecord;
import com.peergrab.core.model.dispute.DisputeCase;
import com.peergrab.core.repository.dispute.DisputeRepository;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.core.model.errand.ArbitrationFavor;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.model.wallet.EscrowOrder;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.core.repository.wallet.FundAuditRepository;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.core.service.dispute.ArbitrationSplitCalculator;
import com.peergrab.core.service.security.ActorRolePolicy;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 仲裁用例：DISPUTED -> SETTLED（支持跑腿 / 部分分账）或 DISPUTED -> REFUNDED（支持发单人）。
 *
 * <p>三种裁决方向的资金路径：
 * <ul>
 *   <li>RUNNER：复用既有全额结算步骤，业务号 settle:{errandId}；</li>
 *   <li>PUBLISHER：复用既有仲裁退款步骤，业务号 refund:{errandId}；</li>
 *   <li>SPLIT：新增原子步骤，业务号 arbitrate:{errandId}，同一事务完成资金 + 裁决记录 + 争议 RESOLVED。</li>
 * </ul>
 * 全额分支的裁决记录/争议收敛由 {@link ArbitrationRecordStep} 补写；钱已提交后
 * 该步骤失败只记日志，重放会按任务终态补写（可自愈）。
 */
@Service
public class ArbitrateErrandService {

    private static final Logger log = LoggerFactory.getLogger(ArbitrateErrandService.class);

    private final ErrandRepository errandRepository;
    private final WalletRepository walletRepository;
    private final RefundErrandService refundService;
    private final ArbitrateSettleStep settleStep;
    private final FundAuditRepository auditRepository;
    private final CacheEvictSupport cacheEvict;
    private final CreditRepository creditRepository;
    private final RealtimeNotifier notifier;
    private final ActorRolePolicy rolePolicy;
    private final DisputeRepository disputeRepository;
    private final ArbitrationRecordStep recordStep;

    @Autowired
    public ArbitrateErrandService(ErrandRepository errandRepository,
                                  WalletRepository walletRepository,
                                  RefundErrandService refundService,
                                  ArbitrateSettleStep settleStep,
                                  FundAuditRepository auditRepository,
                                  CacheEvictSupport cacheEvict,
                                  CreditRepository creditRepository,
                                  RealtimeNotifier notifier,
                                  ActorRolePolicy rolePolicy,
                                  DisputeRepository disputeRepository,
                                  ArbitrationRecordStep recordStep) {
        this.errandRepository = errandRepository;
        this.walletRepository = walletRepository;
        this.refundService = refundService;
        this.settleStep = settleStep;
        this.auditRepository = auditRepository;
        this.cacheEvict = cacheEvict;
        this.creditRepository = creditRepository;
        this.notifier = notifier;
        this.rolePolicy = rolePolicy;
        this.disputeRepository = disputeRepository;
        this.recordStep = recordStep;
    }

    /**
     * @deprecated 仅用于不启动 Spring 的旧单元测试；生产请用 Spring 注入的构造。
     */
    @Deprecated
    public ArbitrateErrandService(ErrandRepository errandRepository,
                                  WalletRepository walletRepository,
                                  RefundErrandService refundService,
                                  ArbitrateSettleStep settleStep,
                                  FundAuditRepository auditRepository,
                                  CacheEvictSupport cacheEvict,
                                  CreditRepository creditRepository,
                                  RealtimeNotifier notifier,
                                  ActorRolePolicy rolePolicy) {
        this(errandRepository, walletRepository, refundService, settleStep, auditRepository,
                cacheEvict, creditRepository, notifier, rolePolicy, null, null);
    }

    /**
     * @deprecated 旧单测兼容构造：固定仲裁员 id。生产请用 Spring 注入的 ActorRolePolicy。
     */
    @Deprecated
    public ArbitrateErrandService(ErrandRepository errandRepository,
                                  WalletRepository walletRepository,
                                  RefundErrandService refundService,
                                  ArbitrateSettleStep settleStep,
                                  FundAuditRepository auditRepository,
                                  CacheEvictSupport cacheEvict,
                                  CreditRepository creditRepository,
                                  RealtimeNotifier notifier,
                                  long arbitratorId) {
        this(errandRepository, walletRepository, refundService, settleStep, auditRepository,
                cacheEvict, creditRepository, notifier, new ActorRolePolicy(arbitratorId), null, null);
    }

    public enum Result {
        SETTLED_TO_RUNNER,
        REFUNDED_TO_PUBLISHER,
        SPLIT_SETTLED,
        ALREADY_DONE,
        CONFLICT
    }

    private void sideEffect(String name, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("仲裁已提交但后置动作失败 name={}（资金结果不受影响）", name, e);
        }
    }

    /**
     * 旧入口：按任务 id 裁决全额方向。保留供历史客户端与旧测试使用。
     * SPLIT 需要 runnerAmountCents，必须走争议维度的新入口。
     */
    public Result arbitrate(long errandId, ArbitrationFavor favor, long operatorId) {
        rolePolicy.requireArbitratorOrAdmin(operatorId);
        if (favor == ArbitrationFavor.SPLIT) {
            throw new BizException(ErrorCode.ARBITRATION_SPLIT_INVALID,
                    "SPLIT 必须指定 runnerAmountCents，请使用 POST /api/arbitration/disputes/{id}/decide");
        }
        Errand errand = errandRepository.findById(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + errandId));
        // 纵深防御：即使交易入口已拦截，也不允许仲裁员裁决与自己相关的争议。
        if (errand.publisherId() == operatorId
                || (errand.grabberId() != null && errand.grabberId() == operatorId)) {
            throw new BizException(ErrorCode.ROLE_NOT_ALLOWED, "仲裁员不能裁决自己是当事人的争议");
        }
        if (errand.status() != ErrandStatus.DISPUTED) {
            // 已经裁决过了（SETTLED/REFUNDED 都是终态）；旧端点裁决的历史争议在此补记录。
            if (errand.status() == ErrandStatus.SETTLED || errand.status() == ErrandStatus.REFUNDED) {
                recordFullDecisionIfDisputeExists(errand, favor, operatorId);
                return Result.ALREADY_DONE;
            }
            throw new BizException(ErrorCode.NOT_ARBITRABLE, "status=" + errand.status());
        }

        if (favor == ArbitrationFavor.PUBLISHER) {
            var r = refundService.arbitrateRefund(errandId, operatorId);
            if (r == RefundErrandService.Result.REFUNDED && errand.grabberId() != null) {
                sideEffect("arbitrate-refund-credit-notify", () -> notifier.creditChanged(
                        errand.grabberId(), creditRepository.scoreOf(errand.grabberId()),
                        CreditEventType.DISPUTE_LOSE.delta(), "争议败诉"));
            }
            if (r == RefundErrandService.Result.REFUNDED
                    || r == RefundErrandService.Result.ALREADY_REFUNDED) {
                recordFullDecisionIfDisputeExists(errand, ArbitrationFavor.PUBLISHER, operatorId);
            }
            return r == RefundErrandService.Result.REFUNDED
                    ? Result.REFUNDED_TO_PUBLISHER
                    : (r == RefundErrandService.Result.ALREADY_REFUNDED ? Result.ALREADY_DONE : Result.CONFLICT);
        }

        // 支持跑腿：走与结算相同的资金分配，但入口状态是 DISPUTED
        EscrowOrder escrow = walletRepository.findEscrowByErrandId(errand.campusId(), errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ESCROW_NOT_FOUND, "errandId=" + errandId));
        if (escrow.status() != EscrowOrder.EscrowStatus.HELD) {
            recordFullDecisionIfDisputeExists(errand, ArbitrationFavor.RUNNER, operatorId);
            return Result.ALREADY_DONE;
        }

        String bizNo = LedgerEntry.settleBizNo(errandId);
        // 账户开通放在事务外，避免 ensure 在事务内先拿 wallet 行锁破坏公共账户锁序。
        walletRepository.ensureUserAccount(errand.grabberId());
        boolean committed = WalletDeadlockRetry.execute(() ->
                settleStep.settleFromDispute(errandId, errand, escrow, bizNo, operatorId));

        if (committed) {
            // 资金已提交：审计优先且逐项兜底，避免推送失败导致"已裁决却返回 500、审计缺失"。
            sideEffect("arbitrate-audit", () -> auditRepository.record(bizNo, "ARBITRATE", errandId, operatorId,
                    String.format("{\"favor\":\"RUNNER\",\"amount\":%d}", escrow.amount().cents()),
                    true, null));
            sideEffect("arbitrate-cache-evict", () -> cacheEvict.evictAfterCommit(errandId));
            sideEffect("arbitrate-realtime", () -> notifier.errandStatusChanged(errandId,
                    errand.publisherId(), errand.grabberId(), "SETTLED", errand.round()));
            recordFullDecisionIfDisputeExists(errand, ArbitrationFavor.RUNNER, operatorId);
            return Result.SETTLED_TO_RUNNER;
        }
        return Result.CONFLICT;
    }

    /**
     * 旧端点（按 errandId 裁决）也把 V3 争议单收敛掉：资金已由 settle/refund 路径完成，
     * 这里补 arbitration_record 并把 dispute 置 RESOLVED；无争议单/已记录时直接跳过。
     */
    private void recordFullDecisionIfDisputeExists(Errand errand, ArbitrationFavor favor, long operatorId) {
        if (disputeRepository == null || recordStep == null || favor == ArbitrationFavor.SPLIT) {
            return;
        }
        var disputeOpt = disputeRepository.findByErrandId(errand.id());
        if (disputeOpt.isEmpty()) {
            return;
        }
        var dispute = disputeOpt.get();
        if (disputeRepository.findArbitrationByDispute(dispute.id()).isPresent()) {
            return;
        }
        try {
            long total = walletRepository.findEscrowByErrandId(errand.campusId(), errand.id())
                    .map(escrow -> escrow.amount().cents())
                    .orElse(0L);
            if (total <= 0) {
                return;
            }
            recordStep.complete(dispute, favor, total, null, operatorId);
        } catch (RuntimeException e) {
            log.error("旧端点裁决完成但补写争议记录失败 errandId={} disputeId={}",
                    errand.id(), dispute.id(), e);
        }
    }

    /**
     * 新入口：按争议 id 裁决，支持 RUNNER / PUBLISHER / SPLIT。
     *
     * <p>幂等：已有 arbitration_record 直接返回 ALREADY_DONE，不再执行业务；
     * 任务已终态但记录缺失时补写记录（资金已提交后的自愈路径）。</p>
     */
    public Result decideByDisputeId(long disputeId, ArbitrationFavor favor, Long runnerAmountCents,
                                    String reason, long operatorId) {
        rolePolicy.requireArbitratorOrAdmin(operatorId);
        if (favor == null) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "favor 不能为空");
        }
        if (disputeRepository == null || recordStep == null) {
            throw new IllegalStateException("争议裁决组件未装配，不能按争议 id 裁决");
        }
        DisputeCase dispute = disputeRepository.findById(disputeId)
                .orElseThrow(() -> new BizException(ErrorCode.DISPUTE_NOT_FOUND,
                        "disputeId=" + disputeId));
        if (disputeRepository.findArbitrationByDispute(disputeId).isPresent()) {
            return Result.ALREADY_DONE;
        }
        Errand errand = errandRepository.findById(dispute.errandId())
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND,
                        "id=" + dispute.errandId()));
        if (errand.publisherId() == operatorId
                || (errand.grabberId() != null && errand.grabberId() == operatorId)) {
            throw new BizException(ErrorCode.ROLE_NOT_ALLOWED, "仲裁员不能裁决自己是当事人的争议");
        }
        if (errand.status() == ErrandStatus.SETTLED || errand.status() == ErrandStatus.REFUNDED) {
            // 资金已裁决、记录可能上次写失败：按终态补写记录后返回幂等结果。
            healTerminalRecord(dispute, errand, reason, operatorId);
            return Result.ALREADY_DONE;
        }
        if (errand.status() != ErrandStatus.DISPUTED) {
            throw new BizException(ErrorCode.NOT_ARBITRABLE, "status=" + errand.status());
        }
        if (favor == ArbitrationFavor.SPLIT) {
            return decideSplit(dispute, errand, runnerAmountCents, reason, operatorId);
        }
        Result full = arbitrate(errand.id(), favor, operatorId);
        if (full == Result.SETTLED_TO_RUNNER || full == Result.REFUNDED_TO_PUBLISHER) {
            recordFullDecision(dispute, favor, escrowTotal(errand), reason, operatorId);
        }
        return full;
    }

    private Result decideSplit(DisputeCase dispute, Errand errand, Long runnerAmountCents,
                               String reason, long operatorId) {
        if (runnerAmountCents == null) {
            throw new BizException(ErrorCode.ARBITRATION_SPLIT_INVALID,
                    "SPLIT 必须提供 runnerAmountCents");
        }
        EscrowOrder escrow = walletRepository.findEscrowByErrandId(errand.campusId(), errand.id())
                .orElseThrow(() -> new BizException(ErrorCode.ESCROW_NOT_FOUND,
                        "errandId=" + errand.id()));
        ArbitrationSplitCalculator.validate(escrow.amount().cents(), runnerAmountCents);
        if (escrow.status() != EscrowOrder.EscrowStatus.HELD) {
            return Result.ALREADY_DONE;
        }
        long runnerGrossCents = runnerAmountCents;
        // 账户开通放事务外：事务内 ensure 会先拿 wallet 行锁，破坏统一锁序。
        walletRepository.ensureUserAccount(errand.grabberId());
        walletRepository.ensureUserAccount(errand.publisherId());
        boolean committed = Boolean.TRUE.equals(WalletDeadlockRetry.execute(() ->
                settleStep.settleSplitFromDispute(errand, escrow, dispute,
                        runnerGrossCents, operatorId, reason)));
        if (!committed) {
            return Result.CONFLICT;
        }
        String bizNo = ArbitrationRecord.splitBizNo(errand.id());
        sideEffect("arbitrate-split-audit", () -> auditRepository.record(bizNo, "ARBITRATE_SPLIT",
                errand.id(), operatorId,
                String.format("{\"disputeId\":%d,\"favor\":\"SPLIT\",\"runnerGross\":%d}",
                        dispute.id(), runnerGrossCents), true, null));
        sideEffect("arbitrate-split-cache-evict", () -> cacheEvict.evictAfterCommit(errand.id()));
        sideEffect("arbitrate-split-realtime", () -> notifier.errandStatusChanged(errand.id(),
                errand.publisherId(), errand.grabberId(), ErrandStatus.SETTLED.name(), errand.round()));
        return Result.SPLIT_SETTLED;
    }

    /** 全额分支：资金先提交，再补裁决记录；失败只记日志，重放时按终态自愈。 */
    private void recordFullDecision(DisputeCase dispute, ArbitrationFavor favor,
                                    long totalCents, String reason, long operatorId) {
        try {
            recordStep.complete(dispute, favor, totalCents, reason, operatorId);
        } catch (RuntimeException e) {
            log.error("资金已裁决但裁决记录写入失败 disputeId={} errandId={}",
                    dispute.id(), dispute.errandId(), e);
        }
    }

    private void healTerminalRecord(DisputeCase dispute, Errand errand, String reason, long operatorId) {
        ArbitrationFavor favor = errand.status() == ErrandStatus.SETTLED
                ? ArbitrationFavor.RUNNER : ArbitrationFavor.PUBLISHER;
        recordFullDecision(dispute, favor, escrowTotal(errand), reason, operatorId);
    }

    private long escrowTotal(Errand errand) {
        return walletRepository.findEscrowByErrandId(errand.campusId(), errand.id())
                .map(escrow -> escrow.amount().cents())
                .orElseThrow(() -> new BizException(ErrorCode.ESCROW_NOT_FOUND,
                        "errandId=" + errand.id()));
    }
}
