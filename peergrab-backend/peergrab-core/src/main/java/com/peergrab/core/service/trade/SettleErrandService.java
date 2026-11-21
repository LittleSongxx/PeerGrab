package com.peergrab.core.service.trade;

import com.peergrab.core.model.wallet.*;

import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.EscrowOrder;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.core.model.wallet.WalletAccount;
import com.peergrab.shared.Result;

import com.peergrab.core.model.credit.CreditEvent;
import com.peergrab.core.model.credit.CreditEventType;
import com.peergrab.core.integration.ranking.CreditRankingStore;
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
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 结算用例：DELIVERED -> SETTLED，资金从托管账户分配给跑腿与佣金账户。
 *
 * ── 并发幂等三道闸门 ──
 *   1. errand CAS：DELIVERED -> SETTLED，只有一个线程能改成功
 *   2. escrow_order 状态 CAS：HELD -> RELEASED，只有一个线程能改成功
 *   3. wallet_ledger 唯一索引：biz_no='settle:{id}' 重复插入撞索引
 * 三道独立的闸门确保"即使前面的被绕过（理论上不可能），后面的也会兜住"。
 *
 * ── 佣金计算 ──
 * 佣金 = 托管金额 × commissionRate，向下取整到分。
 * 跑腿所得 = 托管金额 - 佣金。
 * 这样"跑腿 + 佣金 == 托管"恒成立，不会因四舍五入丢 1 分。
 */
@Service
public class SettleErrandService {

    private static final Logger log = LoggerFactory.getLogger(SettleErrandService.class);
    /** 平台动作在流水中的归属标记；不是账户 owner。 */
    private static final long PLATFORM_LEDGER_USER_ID = -2L;

    private final ErrandRepository errandRepository;
    private final WalletRepository walletRepository;
    private final FundAuditRepository auditRepository;
    private final FundEventOutboxWriter fundEventOutbox;
    private final SnowflakeIdGenerator idGenerator;
    private final double commissionRate;
    private final CacheEvictSupport cacheEvict;
    private final CreditRepository creditRepository;
    private final CreditRankingStore creditRankingStore;
    private final TransactionTemplate transactionTemplate;
    private final RealtimeNotifier notifier;
    /** 资金已提交但后置动作（缓存/榜单/推送）失败次数。 */
    private final Counter sideEffectFailures;

    @org.springframework.beans.factory.annotation.Autowired
    public SettleErrandService(ErrandRepository errandRepository,
                               WalletRepository walletRepository,
                               FundAuditRepository auditRepository,
                               FundEventOutboxWriter fundEventOutbox,
                               SnowflakeIdGenerator idGenerator,
                               CacheEvictSupport cacheEvict,
                               CreditRepository creditRepository,
                               CreditRankingStore creditRankingStore,
                               TransactionTemplate transactionTemplate,
                               RealtimeNotifier notifier,
                               MeterRegistry meterRegistry,
                               @Value("${peergrab.settle.commission-rate:0.05}") double commissionRate) {
        this.errandRepository = errandRepository;
        this.walletRepository = walletRepository;
        this.auditRepository = auditRepository;
        this.fundEventOutbox = fundEventOutbox;
        this.idGenerator = idGenerator;
        this.cacheEvict = cacheEvict;
        this.creditRepository = creditRepository;
        this.creditRankingStore = creditRankingStore;
        this.transactionTemplate = transactionTemplate;
        this.notifier = notifier;
        this.commissionRate = CommissionCalculator.requireValidRate(commissionRate);
        this.sideEffectFailures = Counter.builder("peergrab.settle.side_effect.failures")
                .description("Committed settlements whose cache/ranking/realtime side effect failed")
                .register(meterRegistry);
    }

    /** 单测便捷构造：后置动作计数用 SimpleMeterRegistry。 */
    SettleErrandService(ErrandRepository errandRepository,
                        WalletRepository walletRepository,
                        FundAuditRepository auditRepository,
                        FundEventOutboxWriter fundEventOutbox,
                        SnowflakeIdGenerator idGenerator,
                        CacheEvictSupport cacheEvict,
                        CreditRepository creditRepository,
                        CreditRankingStore creditRankingStore,
                        TransactionTemplate transactionTemplate,
                        RealtimeNotifier notifier,
                        double commissionRate) {
        this(errandRepository, walletRepository, auditRepository, fundEventOutbox, idGenerator, cacheEvict,
                creditRepository, creditRankingStore, transactionTemplate, notifier,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), commissionRate);
    }

    public enum Result { SETTLED, ALREADY_SETTLED, NOT_DUE, CONFLICT }

    /** Result of one bounded automatic-settlement batch. */
    public record BatchResult(int settled, int skipped) {}

    private record AutoSettlement(Errand errand, EscrowOrder escrow,
                                  Money runnerAmount, Money commissionAmount,
                                  String bizNo, FundEvent event) {}

    /** Signals a concurrent manual settlement; the enclosing batch must roll back. */
    private static final class BatchConflictException extends RuntimeException {
        private BatchConflictException(long errandId) {
            super("automatic settlement batch conflicted on errandId=" + errandId);
        }
    }

    /**
     * @param operatorId 发单人确认时传发单人 ID；自动结算时传 Errand.SYSTEM_OPERATOR
     */
    public Result settle(long errandId, long operatorId) {
        Errand errand = errandRepository.findById(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + errandId));

        if (operatorId != Errand.SYSTEM_OPERATOR && operatorId != errand.publisherId()) {
            throw new BizException(ErrorCode.NOT_PUBLISHER, "actor=" + operatorId);
        }

        if (errand.status() == ErrandStatus.SETTLED) {
            return Result.ALREADY_SETTLED;
        }
        if (errand.status() != ErrandStatus.DELIVERED) {
            throw new BizException(ErrorCode.ILLEGAL_STATE_TRANSITION,
                    "只有已送达任务可以结算，status=" + errand.status());
        }
        // MQ 定时消息可能早于数据库截止时间到达：明确返回 NOT_DUE 让消费者 ACK，
        // 由 5 秒一轮的到期扫描在截止后完成结算，避免把"早到"误记为并发冲突。
        if (operatorId == Errand.SYSTEM_OPERATOR
                && errand.autoSettleDeadlineAt() != null
                && errand.autoSettleDeadlineAt().isAfter(java.time.Instant.now())) {
            return Result.NOT_DUE;
        }

        EscrowOrder escrow = walletRepository.findEscrowByErrandId(errand.campusId(), errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ESCROW_NOT_FOUND, "errandId=" + errandId));

        // 计算佣金（向下取整，余数归跑腿）
        long totalCents = escrow.amount().cents();
        long commissionCents = commissionCents(totalCents);
        long runnerCents = totalCents - commissionCents;
        Money runnerAmount = Money.ofCents(runnerCents);
        Money commissionAmount = Money.ofCents(commissionCents);

        String bizNo = LedgerEntry.settleBizNo(errandId);
        FundEvent event = new FundEvent(bizNo, "SETTLED", errandId, errand.publisherId(),
                errand.grabberId() != null ? errand.grabberId() : 0L, runnerCents, commissionCents);

        // 账户开通放在事务外：ODKU 对已存在的 wallet 行取 X 锁，若放在事务内、
        // 公共账户加锁之前，会与发布/退款形成 wallet→escrow 与 escrow→wallet 的环。
        walletRepository.ensureUserAccount(errand.grabberId());

        // 一个用例事务涵盖状态、资金、信用和 outbox；CAS 冲突回滚整个事务。
        boolean committed = WalletDeadlockRetry.execute(() ->
                Boolean.TRUE.equals(transactionTemplate.execute(status -> {
                    boolean applied = doSettle(errandId, errand, escrow,
                            runnerAmount, commissionAmount, bizNo, operatorId);
                    if (!applied) {
                        status.setRollbackOnly();
                        return false;
                    }
                    fundEventOutbox.append(event);
                    auditRepository.record(bizNo, "SETTLE", errandId, operatorId,
                            String.format("{\"runner\":%d,\"commission\":%d}", runnerCents, commissionCents),
                            true, null);
                    return true;
                })));

        if (committed) {
            // 资金已提交：以下都是可降级副作用，逐项兜底，任何一项失败都不影响结算结果，
            // 也绝不能中断后续项的通知。
            sideEffect("cache-evict", () -> cacheEvict.evictAfterCommit(errandId));
            Integer runnerScore = null;
            if (errand.grabberId() != null) {
                try {
                    runnerScore = creditRepository.scoreOf(errand.grabberId());
                } catch (RuntimeException e) {
                    sideEffectFailures.increment();
                    log.warn("结算已提交但信用分查询失败 errandId={}", errandId, e);
                }
            }
            final Integer scoreSnapshot = runnerScore;
            sideEffect("ranking", () -> {
                if (errand.grabberId() != null) {
                    creditRankingStore.update(errand.campusId(), errand.grabberId(), scoreSnapshot);
                }
            });
            sideEffect("realtime", () -> {
                notifier.errandStatusChanged(errandId, errand.publisherId(), errand.grabberId(),
                        com.peergrab.core.model.errand.ErrandStatus.SETTLED.name(), errand.round());
                if (errand.grabberId() != null && scoreSnapshot != null) {
                    notifier.creditChanged(errand.grabberId(), scoreSnapshot,
                            com.peergrab.core.model.credit.CreditEventType.SETTLE.delta(), "完成结算");
                }
            });
            return Result.SETTLED;
        }
        return Result.CONFLICT;
    }

    /**
     * Settles a bounded page of due errands in one transaction.  Every errand
     * still passes the same errand/escrow CAS gates as the single-item path.  A
     * concurrent escrow race aborts the whole page so the worker can replay the
     * page through the original idempotent single-item method; this prevents a
     * partially applied batch from ever being reported as successful.
     */
    public BatchResult settleAutoBatch(List<Errand> dueErrands) {
        if (dueErrands == null || dueErrands.isEmpty()) return new BatchResult(0, 0);

        List<AutoSettlement> candidates = new ArrayList<>(dueErrands.size());
        int skipped = 0;
        for (Errand errand : dueErrands) {
            if (errand == null || errand.status() != ErrandStatus.DELIVERED) {
                skipped++;
                continue;
            }
            if (errand.grabberId() == null) {
                throw new IllegalStateException("delivered errand has no grabberId errandId=" + errand.id());
            }
            EscrowOrder escrow = walletRepository.findEscrowByErrandId(errand.campusId(), errand.id())
                    .orElseThrow(() -> new BizException(ErrorCode.ESCROW_NOT_FOUND,
                            "errandId=" + errand.id()));
            long totalCents = escrow.amount().cents();
            long commissionCents = commissionCents(totalCents);
            long runnerCents = totalCents - commissionCents;
            String bizNo = LedgerEntry.settleBizNo(errand.id());
            candidates.add(new AutoSettlement(errand, escrow, Money.ofCents(runnerCents),
                    Money.ofCents(commissionCents), bizNo,
                    new FundEvent(bizNo, "SETTLED", errand.id(), errand.publisherId(),
                            errand.grabberId(), runnerCents, commissionCents)));
        }
        if (candidates.isEmpty()) return new BatchResult(0, skipped);

        // 事务外按 grabberId 升序幂等开通账户，避免 ensure 在事务内插队破坏全局锁序。
        candidates.stream().map(item -> item.errand().grabberId())
                .distinct().sorted().forEach(walletRepository::ensureUserAccount);

        List<AutoSettlement> committed = new ArrayList<>(candidates.size());
        final int initialSkipped = skipped;
        BatchResult transactionResult = WalletDeadlockRetry.execute(() ->
                transactionTemplate.execute(status -> {
                    committed.clear();
                    List<AutoSettlement> applied = new ArrayList<>(candidates.size());
                    int transactionSkipped = initialSkipped;
                    for (AutoSettlement item : candidates) {
                        Errand errand = item.errand();
                        if (errandRepository.casAutoSettle(errand.id(), errand.version()) == 0) {
                            transactionSkipped++;
                            continue;
                        }
                        if (walletRepository.casEscrowStatus(errand.campusId(), errand.id(),
                                EscrowOrder.EscrowStatus.HELD, EscrowOrder.EscrowStatus.RELEASED) == 0) {
                            throw new BatchConflictException(errand.id());
                        }
                        errandRepository.appendStatusLog(errand.id(), ErrandStatus.DELIVERED,
                                ErrandStatus.SETTLED, errand.round(), Errand.SYSTEM_OPERATOR);
                        applied.add(item);
                    }
                    if (applied.isEmpty()) return new BatchResult(0, transactionSkipped);

                    List<WalletRepository.OwnerRef> refs = new ArrayList<>(applied.size() * 3);
                    for (AutoSettlement item : applied) {
                        Errand refErrand = item.errand();
                        refs.add(new WalletRepository.OwnerRef(refErrand.id(), AccountType.ESCROW));
                        refs.add(new WalletRepository.OwnerRef(refErrand.id(), AccountType.COMMISSION));
                        refs.add(new WalletRepository.OwnerRef(refErrand.grabberId(), AccountType.USER));
                    }
                    Map<WalletRepository.OwnerRef, WalletAccount> accounts = walletRepository.findByOwners(refs);
                    List<WalletPosting.BatchTransfer> transfers = new ArrayList<>(applied.size());
                    for (AutoSettlement item : applied) {
                        Errand errand = item.errand();
                        WalletAccount escrowAccount = requiredAccount(accounts,
                                new WalletRepository.OwnerRef(errand.id(), AccountType.ESCROW));
                        WalletAccount runnerAccount = requiredAccount(accounts,
                                new WalletRepository.OwnerRef(errand.grabberId(), AccountType.USER));
                        WalletAccount commissionAccount = requiredAccount(accounts,
                                new WalletRepository.OwnerRef(errand.id(), AccountType.COMMISSION));
                        List<WalletPosting.Leg> legs = new ArrayList<>();
                        legs.add(WalletPosting.Leg.debit(escrowAccount.id(), errand.publisherId(), item.escrow().amount()));
                        legs.add(WalletPosting.Leg.credit(runnerAccount.id(), errand.grabberId(), item.runnerAmount()));
                        if (item.commissionAmount().cents() > 0) {
                            legs.add(WalletPosting.Leg.credit(commissionAccount.id(),
                                    PLATFORM_LEDGER_USER_ID, item.commissionAmount()));
                        }
                        transfers.add(new WalletPosting.BatchTransfer(item.bizNo(), LedgerEntry.RefType.SETTLE,
                                errand.id(), legs));
                    }
                    WalletPosting.postBatch(walletRepository, idGenerator, transfers);
                    for (AutoSettlement item : applied) {
                        Errand errand = item.errand();
                        creditRepository.applyEvent(new CreditEvent(
                                idGenerator.nextId(), CreditEvent.settleBizNo(errand.id()), errand.grabberId(),
                                CreditEventType.SETTLE, CreditEventType.SETTLE.delta(), "ERRAND", errand.id(),
                                java.time.Instant.now()));
                        fundEventOutbox.append(item.event());
                        auditRepository.record(item.bizNo(), "SETTLE", errand.id(),
                                Errand.SYSTEM_OPERATOR,
                                String.format("{\"runner\":%d,\"commission\":%d}",
                                        item.runnerAmount().cents(), item.commissionAmount().cents()),
                                true, null);
                    }
                    committed.addAll(applied);
                    return new BatchResult(applied.size(), transactionSkipped);
                }));

        // Preserve the single-item post-commit side effects.  They are deliberately
        // outside the long account-locking transaction and may be retried by the
        // normal cache/ranking reconciliation paths if an external system is down.
        for (AutoSettlement item : committed) {
            Errand errand = item.errand();
            sideEffect("batch-cache-evict", () -> cacheEvict.evictAfterCommit(errand.id()));
            Integer runnerScore = null;
            try {
                runnerScore = creditRepository.scoreOf(errand.grabberId());
            } catch (RuntimeException e) {
                sideEffectFailures.increment();
                log.warn("批量结算已提交但信用分查询失败 errandId={}", errand.id(), e);
            }
            final Integer scoreSnapshot = runnerScore;
            sideEffect("batch-ranking", () ->
                    creditRankingStore.update(errand.campusId(), errand.grabberId(), scoreSnapshot));
            sideEffect("batch-realtime", () -> {
                notifier.errandStatusChanged(errand.id(), errand.publisherId(), errand.grabberId(),
                        ErrandStatus.SETTLED.name(), errand.round());
                if (scoreSnapshot != null) {
                    notifier.creditChanged(errand.grabberId(), scoreSnapshot,
                            CreditEventType.SETTLE.delta(), "完成结算");
                }
            });
        }
        return transactionResult;
    }

    /**
     * 结算的事务体。由 TransactionTemplate 包裹执行（见 settle 里的注释），
     * 不依赖 @Transactional 代理——lambda 自调用场景下代理不可靠。
     */
    private long commissionCents(long totalCents) {
        return CommissionCalculator.commissionCents(totalCents, commissionRate);
    }

    boolean doSettle(long errandId, Errand errand, EscrowOrder escrow,
                     Money runnerAmount, Money commissionAmount, String bizNo, long operatorId) {
        // 所有资金终态先锁任务、再锁托管单，避免结算与仲裁退款互相等待。
        int errandUpdated = operatorId == Errand.SYSTEM_OPERATOR
                ? errandRepository.casAutoSettle(errandId, errand.version())
                : errandRepository.casSettle(errandId, errand.version());
        if (errandUpdated == 0) {
            log.info("结算幂等：errand 已非 DELIVERED errandId={}", errandId);
            return false;
        }
        int escrowUpdated = walletRepository.casEscrowStatus(errand.campusId(), errandId,
                EscrowOrder.EscrowStatus.HELD, EscrowOrder.EscrowStatus.RELEASED);
        if (escrowUpdated == 0) {
            log.info("结算冲突：escrow 已非 HELD errandId={}", errandId);
            return false;
        }
        errandRepository.appendStatusLog(errandId,
                com.peergrab.core.model.errand.ErrandStatus.DELIVERED,
                com.peergrab.core.model.errand.ErrandStatus.SETTLED,
                errand.round(), operatorId);

        // 资金转移：本任务托管户 -> 跑腿 + 本任务佣金户（发布时已幂等开户）
        var escrowRef = new WalletRepository.OwnerRef(errandId, AccountType.ESCROW);
        var runnerRef = new WalletRepository.OwnerRef(errand.grabberId(), AccountType.USER);
        var commissionRef = new WalletRepository.OwnerRef(errandId, AccountType.COMMISSION);
        Map<WalletRepository.OwnerRef, WalletAccount> accounts = walletRepository.findByOwners(
                List.of(escrowRef, runnerRef, commissionRef));
        WalletAccount escrowAccount = requiredAccount(accounts, escrowRef);
        WalletAccount runnerAccount = requiredAccount(accounts, runnerRef);
        WalletAccount commissionAccount = requiredAccount(accounts, commissionRef);

        var legs = new ArrayList<WalletPosting.Leg>();
        legs.add(WalletPosting.Leg.debit(escrowAccount.id(), errand.publisherId(), escrow.amount()));
        legs.add(WalletPosting.Leg.credit(runnerAccount.id(), errand.grabberId(), runnerAmount));
        if (commissionAmount.cents() > 0) {
            legs.add(WalletPosting.Leg.credit(commissionAccount.id(),
                    PLATFORM_LEDGER_USER_ID, commissionAmount));
        }
        WalletPosting.post(walletRepository, idGenerator, bizNo, LedgerEntry.RefType.SETTLE,
                errandId, legs);

        // 信用事件与资金动作同事务：结算成功则跑腿 +2 分，无中间态（P5 验收标准第 5 条）。
        // biz_no 唯一索引保证重复结算不重复计分
        creditRepository.applyEvent(new CreditEvent(
                idGenerator.nextId(), CreditEvent.settleBizNo(errandId), errand.grabberId(),
                CreditEventType.SETTLE, CreditEventType.SETTLE.delta(), "ERRAND", errandId,
                java.time.Instant.now()));
        return true;
    }

    /** 已提交资金的后置动作统一兜底：失败只告警计数，不回滚、不中断后续动作。 */
    private void sideEffect(String name, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            sideEffectFailures.increment();
            log.warn("结算已提交但后置动作失败 action={}，可通过对账/校准/重推恢复", name, e);
        }
    }

    private WalletAccount requiredAccount(Map<WalletRepository.OwnerRef, WalletAccount> accounts,
                                          WalletRepository.OwnerRef ref) {
        WalletAccount account = accounts == null ? null : accounts.get(ref);
        if (account == null) {
            throw new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                    "wallet account missing owner=" + ref.ownerId() + " type=" + ref.type());
        }
        return account;
    }
}
