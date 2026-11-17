package com.peergrab.core.service.trade;

import com.peergrab.core.model.wallet.*;

import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.EscrowOrder;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.core.model.wallet.WalletAccount;
import com.peergrab.shared.Result;

import com.peergrab.core.model.credit.CreditEvent;
import com.peergrab.core.model.credit.CreditEventType;
import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.repository.wallet.FundAuditRepository;
import com.peergrab.core.repository.wallet.FundEventOutboxWriter;
import com.peergrab.core.repository.wallet.FundEventOutboxWriter.FundEvent;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.peergrab.core.service.security.ActorRolePolicy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * 退款用例。两种触发场景：
 *   1. 发单人取消（DRAFT/PUBLISHED → CANCELLED）
 *   2. 仲裁支持发单人（DISPUTED → REFUNDED）
 *
 * 资金流向：托管账户 → 发单人账户，全额退回，无佣金。
 */
@Service
public class RefundErrandService {

    private static final Logger log = LoggerFactory.getLogger(RefundErrandService.class);

    private final ErrandRepository errandRepository;
    private final WalletRepository walletRepository;
    private final FundAuditRepository auditRepository;
    private final FundEventOutboxWriter fundEventOutbox;
    private final SnowflakeIdGenerator idGenerator;
    private final CacheEvictSupport cacheEvict;
    private final TransactionTemplate transactionTemplate;
    private final RealtimeNotifier notifier;
    private final CreditRepository creditRepository;
    private final ActorRolePolicy rolePolicy;

    @org.springframework.beans.factory.annotation.Autowired
    public RefundErrandService(ErrandRepository errandRepository,
                               WalletRepository walletRepository,
                               FundAuditRepository auditRepository,
                               FundEventOutboxWriter fundEventOutbox,
                               SnowflakeIdGenerator idGenerator,
                               CacheEvictSupport cacheEvict,
                               TransactionTemplate transactionTemplate,
                               RealtimeNotifier notifier,
                               CreditRepository creditRepository,
                               ActorRolePolicy rolePolicy) {
        this.errandRepository = errandRepository;
        this.walletRepository = walletRepository;
        this.auditRepository = auditRepository;
        this.fundEventOutbox = fundEventOutbox;
        this.idGenerator = idGenerator;
        this.cacheEvict = cacheEvict;
        this.transactionTemplate = transactionTemplate;
        this.notifier = notifier;
        this.creditRepository = creditRepository;
        this.rolePolicy = rolePolicy;
    }

    /**
     * @deprecated 旧单测兼容构造：固定仲裁员 id。生产请用 Spring 注入的 ActorRolePolicy。
     */
    @Deprecated
    public RefundErrandService(ErrandRepository errandRepository,
                               WalletRepository walletRepository,
                               FundAuditRepository auditRepository,
                               FundEventOutboxWriter fundEventOutbox,
                               SnowflakeIdGenerator idGenerator,
                               CacheEvictSupport cacheEvict,
                               TransactionTemplate transactionTemplate,
                               RealtimeNotifier notifier,
                               CreditRepository creditRepository,
                               long arbitratorId) {
        this(errandRepository, walletRepository, auditRepository, fundEventOutbox, idGenerator,
                cacheEvict, transactionTemplate, notifier, creditRepository,
                new ActorRolePolicy(arbitratorId));
    }

    public enum Result { REFUNDED, ALREADY_REFUNDED, CONFLICT }

    /** 发单人主动取消 */
    public Result cancelAndRefund(long errandId, long publisherId) {
        Errand errand = errandRepository.findById(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + errandId));
        if (errand.publisherId() != publisherId) {
            throw new BizException(ErrorCode.NOT_PUBLISHER, "actor=" + publisherId);
        }
        if (errand.status() == ErrandStatus.CANCELLED) return existingRefundResult(errand);
        ErrandStatus from = errand.status();
        long version = errand.version();
        errand.cancelByPublisher(publisherId, version);
        return doRefund(errandId, errand, from, ErrandStatus.CANCELLED, version, publisherId);
    }

    /** 仲裁支持发单人 */
    public Result arbitrateRefund(long errandId, long operatorId) {
        rolePolicy.requireArbitrator(operatorId);
        Errand errand = errandRepository.findById(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + errandId));
        if (errand.publisherId() == operatorId
                || (errand.grabberId() != null && errand.grabberId() == operatorId)) {
            throw new BizException(ErrorCode.ROLE_NOT_ALLOWED, "仲裁员不能裁决自己是当事人的争议");
        }
        if (errand.status() == ErrandStatus.REFUNDED) return existingRefundResult(errand);
        if (errand.status() != ErrandStatus.DISPUTED) {
            throw new BizException(ErrorCode.NOT_ARBITRABLE, "status=" + errand.status());
        }
        long version = errand.version();
        errand.arbitrateToPublisher(version);
        return doRefund(errandId, errand, ErrandStatus.DISPUTED,
                ErrandStatus.REFUNDED, version, operatorId);
    }

    private Result existingRefundResult(Errand errand) {
        EscrowOrder escrow = walletRepository.findEscrowByErrandId(errand.campusId(), errand.id())
                .orElseThrow(() -> new BizException(ErrorCode.ESCROW_NOT_FOUND,
                        "errandId=" + errand.id()));
        return escrow.status() == EscrowOrder.EscrowStatus.REFUNDED
                ? Result.ALREADY_REFUNDED : Result.CONFLICT;
    }

    private Result doRefund(long errandId, Errand errand, ErrandStatus from,
                            ErrandStatus to, long expectedVersion, long operatorId) {
        EscrowOrder escrow = walletRepository.findEscrowByErrandId(errand.campusId(), errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ESCROW_NOT_FOUND, "errandId=" + errandId));
        if (escrow.status() != EscrowOrder.EscrowStatus.HELD) {
            return Result.CONFLICT;
        }

        String bizNo = LedgerEntry.refundBizNo(errandId);
        FundEvent event = new FundEvent(bizNo, "REFUNDED", errandId, errand.publisherId(),
                errand.grabberId() != null ? errand.grabberId() : 0L, escrow.amount().cents(), 0);

        // 账户开通放在事务外：事务内 ensure 会在公共账户之前拿 wallet 行锁，破坏全局锁序。
        walletRepository.ensureUserAccount(escrow.publisherId());

        // 一个用例事务涵盖状态、退款、信用和 outbox；CAS 冲突回滚整个事务。
        boolean committed = WalletDeadlockRetry.execute(() ->
                Boolean.TRUE.equals(transactionTemplate.execute(status -> {
                    boolean applied = doRefundInTx(errand, escrow, bizNo, from, to,
                            expectedVersion, operatorId);
                    if (!applied) {
                        status.setRollbackOnly();
                        return false;
                    }
                    fundEventOutbox.append(event);
                    return true;
                })));
        if (committed) {
            // 资金已提交：审计最关键，必须排在其它可降级副作用之前且独立兜底。
            sideEffect("refund-audit", () -> auditRepository.record(bizNo, "REFUND", errandId, operatorId,
                    String.format("{\"amount\":%d}", escrow.amount().cents()), true, null));
            sideEffect("refund-cache-evict", () -> cacheEvict.evictAfterCommit(errandId));
            sideEffect("refund-realtime", () -> notifier.errandStatusChanged(errandId, errand.publisherId(),
                    errand.grabberId(), to.name(), errand.round()));
            return Result.REFUNDED;
        }
        return Result.CONFLICT;
    }

    private void sideEffect(String name, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("退款已提交但后置动作失败 name={} errandId={}（可运维补偿，不影响资金结果）",
                    name, e);
        }
    }

    /** 退款事务体，由 TransactionTemplate 包裹（见 doRefund 注释） */
    boolean doRefundInTx(Errand errand, EscrowOrder escrow, String bizNo,
                         ErrandStatus from, ErrandStatus to, long expectedVersion, long operatorId) {
        long errandId = errand.id();
        int updated = to == ErrandStatus.CANCELLED
                ? errandRepository.casCancel(errandId, expectedVersion)
                : errandRepository.casRefundFromDispute(errandId, expectedVersion);
        if (updated == 0) return false;

        int escrowed = walletRepository.casEscrowStatus(errand.campusId(), errandId,
                EscrowOrder.EscrowStatus.HELD, EscrowOrder.EscrowStatus.REFUNDED);
        if (escrowed == 0) return false;

        errandRepository.appendStatusLog(errandId, from, to, errand.round(), operatorId);

        // 每单独立托管户：发布时创建，退款只退本任务托管户。
        WalletAccount escrowAccount = walletRepository.findByOwner(errandId, AccountType.ESCROW)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND, "escrow=" + errandId));
        WalletAccount publisherAccount = walletRepository.findByOwner(escrow.publisherId(), AccountType.USER).orElseThrow();

        WalletPosting.post(walletRepository, idGenerator, bizNo, LedgerEntry.RefType.REFUND,
                errandId, List.of(
                        WalletPosting.Leg.debit(escrowAccount.id(), escrow.publisherId(), escrow.amount()),
                        WalletPosting.Leg.credit(publisherAccount.id(), escrow.publisherId(), escrow.amount())));
        if (to == ErrandStatus.REFUNDED && errand.grabberId() != null) {
            creditRepository.applyEvent(new CreditEvent(
                    idGenerator.nextId(),
                    CreditEvent.disputeLoseBizNo(errandId, errand.grabberId()),
                    errand.grabberId(), CreditEventType.DISPUTE_LOSE,
                    CreditEventType.DISPUTE_LOSE.delta(), "ERRAND", errandId,
                    java.time.Instant.now()));
        }
        return true;
    }
}
