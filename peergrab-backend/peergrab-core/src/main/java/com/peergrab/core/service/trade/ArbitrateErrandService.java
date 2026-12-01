package com.peergrab.core.service.trade;

import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.core.model.credit.CreditEventType;
import com.peergrab.core.model.dispute.DisputeCase;
import com.peergrab.core.model.errand.ArbitrationFavor;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.wallet.EscrowOrder;
import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.repository.dispute.DisputeRepository;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.core.service.dispute.ArbitrationSplitCalculator;
import com.peergrab.core.service.security.ActorRolePolicy;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Route both arbitration entry points through the same atomic decision. */
@Service
public class ArbitrateErrandService {
    private static final Logger log = LoggerFactory.getLogger(ArbitrateErrandService.class);
    private final ErrandRepository errands;
    private final WalletRepository wallets;
    private final RefundErrandService refund;
    private final ArbitrateSettleStep settle;
    private final CacheEvictSupport cache;
    private final CreditRepository credit;
    private final RealtimeNotifier notifier;
    private final ActorRolePolicy roles;
    private final DisputeRepository disputes;
    private final ArbitrationRecordStep records;

    public ArbitrateErrandService(ErrandRepository errands, WalletRepository wallets, RefundErrandService refund,
                                  ArbitrateSettleStep settle, CacheEvictSupport cache, CreditRepository credit,
                                  RealtimeNotifier notifier, ActorRolePolicy roles,
                                  DisputeRepository disputes, ArbitrationRecordStep records) {
        this.errands = errands;
        this.wallets = wallets;
        this.refund = refund;
        this.settle = settle;
        this.cache = cache;
        this.credit = credit;
        this.notifier = notifier;
        this.roles = roles;
        this.disputes = disputes;
        this.records = records;
    }

    public enum Result { SETTLED_TO_RUNNER, REFUNDED_TO_PUBLISHER, SPLIT_SETTLED, ALREADY_DONE, CONFLICT }

    public Result arbitrate(long errandId, ArbitrationFavor favor, long operatorId) {
        roles.requireArbitratorOrAdmin(operatorId);
        Errand task = readTask(errandId);
        requireIndependentOperator(task, operatorId);
        if (favor == ArbitrationFavor.SPLIT) {
            throw new BizException(ErrorCode.ARBITRATION_SPLIT_INVALID, "部分分账需要提供跑腿金额");
        }
        DisputeCase dispute = disputes.findByErrandId(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.DISPUTE_NOT_FOUND, "errandId=" + errandId));
        return decide(dispute, task, favor, null, null, operatorId);
    }

    public Result decideByDisputeId(long disputeId, ArbitrationFavor favor, Long runnerAmountCents,
                                    String reason, long operatorId) {
        roles.requireArbitratorOrAdmin(operatorId);
        DisputeCase dispute = disputes.findById(disputeId)
                .orElseThrow(() -> new BizException(ErrorCode.DISPUTE_NOT_FOUND, "id=" + disputeId));
        Errand task = readTask(dispute.errandId());
        requireIndependentOperator(task, operatorId);
        return decide(dispute, task, favor, runnerAmountCents, reason, operatorId);
    }

    private Result decide(DisputeCase dispute, Errand task, ArbitrationFavor favor, Long runnerAmount,
                          String reason, long operatorId) {
        if (favor == null) throw new BizException(ErrorCode.INVALID_ARGUMENT, "favor 不能为空");
        if (disputes.findArbitrationByDispute(dispute.id()).isPresent()) return Result.ALREADY_DONE;
        if (task.status() == ErrandStatus.SETTLED || task.status() == ErrandStatus.REFUNDED) {
            records.repair(dispute, task);
            return Result.ALREADY_DONE;
        }
        if (task.status() != ErrandStatus.DISPUTED || dispute.status().resolved()) {
            throw new BizException(ErrorCode.NOT_ARBITRABLE, "status=" + task.status());
        }
        if (favor == ArbitrationFavor.PUBLISHER) {
            var outcome = refund.arbitrateRefund(dispute, task, operatorId, reason);
            if (outcome == RefundErrandService.Result.REFUNDED) {
                if (task.grabberId() != null) {
                    sideEffect(task.id(), () -> notifier.creditChanged(task.grabberId(), credit.scoreOf(task.grabberId()),
                            CreditEventType.DISPUTE_LOSE.delta(), "争议败诉"));
                }
                return Result.REFUNDED_TO_PUBLISHER;
            }
            return concurrentResult(dispute);
        }

        EscrowOrder escrow = wallets.findEscrowByErrandId(task.campusId(), task.id())
                .orElseThrow(() -> new BizException(ErrorCode.ESCROW_NOT_FOUND, "errandId=" + task.id()));
        if (escrow.status() != EscrowOrder.EscrowStatus.HELD) return concurrentResult(dispute);
        boolean split = favor == ArbitrationFavor.SPLIT;
        if (split) {
            if (runnerAmount == null) {
                throw new BizException(ErrorCode.ARBITRATION_SPLIT_INVALID, "部分分账需要提供跑腿金额");
            }
            ArbitrationSplitCalculator.validate(escrow.amount().cents(), runnerAmount);
            wallets.ensureUserAccount(task.publisherId());
        }
        wallets.ensureUserAccount(task.grabberId());
        boolean applied = WalletDeadlockRetry.execute(() -> split
                ? settle.settleSplitFromDispute(task, escrow, dispute, runnerAmount, operatorId, reason)
                : settle.settleFromDispute(task, escrow, dispute, operatorId, reason));
        if (!applied) return concurrentResult(dispute);
        sideEffect(task.id(), () -> cache.evictAfterCommit(task.id()));
        sideEffect(task.id(), () -> notifier.errandStatusChanged(task.id(), task.publisherId(),
                task.grabberId(), ErrandStatus.SETTLED.name(), task.round()));
        return split ? Result.SPLIT_SETTLED : Result.SETTLED_TO_RUNNER;
    }

    private Result concurrentResult(DisputeCase dispute) {
        return disputes.findArbitrationByDispute(dispute.id()).isPresent() ? Result.ALREADY_DONE : Result.CONFLICT;
    }

    private Errand readTask(long id) {
        return errands.findById(id).orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + id));
    }

    private static void requireIndependentOperator(Errand task, long operator) {
        if (task.publisherId() == operator || (task.grabberId() != null && task.grabberId() == operator)) {
            throw new BizException(ErrorCode.ROLE_NOT_ALLOWED, "仲裁员不能裁决自己是当事人的争议");
        }
    }

    private static void sideEffect(long errandId, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("仲裁已提交，后处理失败 errandId={}", errandId, e);
        }
    }
}
