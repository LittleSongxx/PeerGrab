package com.peergrab.core.service.trade;

import com.peergrab.core.model.wallet.*;

import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.EscrowOrder;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.core.model.wallet.WalletAccount;

import com.peergrab.core.service.dispute.ArbitrationSplitCalculator;
import com.peergrab.core.model.credit.CreditEvent;
import com.peergrab.core.model.credit.CreditEventType;
import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.model.dispute.ArbitrationRecord;
import com.peergrab.core.model.dispute.DisputeCase;
import com.peergrab.core.repository.dispute.DisputeRepository;
import com.peergrab.core.model.errand.ArbitrationFavor;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.repository.wallet.FundAuditRepository;
import com.peergrab.core.repository.wallet.FundEventOutboxWriter;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 仲裁裁给跑腿 / 部分分账时的事务性资金步骤。
 *
 * 单独拆成一个 Bean 而不是写在 ArbitrateErrandService 里，是为了避开
 * @Transactional 同类自调用失效——同一个坑 P1 用 GrabTransactionalStep 避过、
 * P2 在 TimeoutTransferService 上重犯过一次，这里不再重复。
 *
 * <p>SPLIT 的资金、状态、裁决记录、争议 RESOLVED 四个动作必须在一个事务里：
 * 少写裁决记录会让争议永久挂在 OPEN；先写记录后动钱又会出现“记录有、钱没动”。</p>
 */
@Component
public class ArbitrateSettleStep {

    private static final Logger log = LoggerFactory.getLogger(ArbitrateSettleStep.class);
    /** 平台动作在流水中的归属标记；不是账户 owner。 */
    private static final long PLATFORM_LEDGER_USER_ID = -2L;
    private static final int MAX_REASON_CHARS = 500;

    private final ErrandRepository errandRepository;
    private final WalletRepository walletRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final CreditRepository creditRepository;
    private final FundEventOutboxWriter fundEventOutbox;
    private final DisputeRepository disputeRepository;
    private final FundAuditRepository auditRepository;
    private final double commissionRate;

    @Autowired
    public ArbitrateSettleStep(ErrandRepository errandRepository,
                               WalletRepository walletRepository,
                               SnowflakeIdGenerator idGenerator,
                               CreditRepository creditRepository,
                               FundEventOutboxWriter fundEventOutbox,
                               DisputeRepository disputeRepository,
                               FundAuditRepository auditRepository,
                               @Value("${peergrab.settle.commission-rate:0.05}") double commissionRate) {
        this.errandRepository = errandRepository;
        this.walletRepository = walletRepository;
        this.idGenerator = idGenerator;
        this.creditRepository = creditRepository;
        this.fundEventOutbox = fundEventOutbox;
        this.disputeRepository = disputeRepository;
        this.auditRepository = auditRepository;
        this.commissionRate = CommissionCalculator.requireValidRate(commissionRate);
    }

    /**
     * @deprecated 兼容不装配争议模块的旧单测；生产请用八参构造。
     */
    @Deprecated
    public ArbitrateSettleStep(ErrandRepository errandRepository,
                               WalletRepository walletRepository,
                               SnowflakeIdGenerator idGenerator,
                               CreditRepository creditRepository,
                               FundEventOutboxWriter fundEventOutbox,
                               double commissionRate) {
        this(errandRepository, walletRepository, idGenerator, creditRepository, fundEventOutbox,
                null, null, commissionRate);
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean settleFromDispute(long errandId, Errand errand, EscrowOrder escrow,
                                     String bizNo, long operatorId) {
        // 与普通结算、退款使用相同锁顺序：先任务，再托管单。
        if (errandRepository.casSettleFromDispute(errandId, errand.version()) == 0) {
            log.info("仲裁结算幂等：errand 已非 DISPUTED errandId={}", errandId);
            return false;
        }
        if (walletRepository.casEscrowStatus(errand.campusId(), errandId,
                EscrowOrder.EscrowStatus.HELD, EscrowOrder.EscrowStatus.RELEASED) == 0) {
            log.info("仲裁结算冲突：escrow 已非 HELD errandId={}", errandId);
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            return false;
        }
        errandRepository.appendStatusLog(errandId, ErrandStatus.DISPUTED, ErrandStatus.SETTLED,
                errand.round(), operatorId);

        long total = escrow.amount().cents();
        long commissionCents = total - runnerNetCents(total);
        Money runnerAmount = Money.ofCents(runnerNetCents(total));
        Money commissionAmount = Money.ofCents(commissionCents);

        WalletAccount escrowAccount = walletRepository
                .findByOwner(errandId, AccountType.ESCROW)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND, "escrow=" + errandId));
        WalletAccount runnerAccount = walletRepository
                .findByOwner(errand.grabberId(), AccountType.USER)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                        "runner=" + errand.grabberId()));
        WalletAccount commissionAccount = walletRepository
                .findByOwner(errandId, AccountType.COMMISSION)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                        "commission=" + errandId));

        var legs = new ArrayList<WalletPosting.Leg>();
        legs.add(WalletPosting.Leg.debit(escrowAccount.id(), errand.publisherId(), escrow.amount()));
        legs.add(WalletPosting.Leg.credit(runnerAccount.id(), errand.grabberId(), runnerAmount));
        if (commissionCents > 0) {
            legs.add(WalletPosting.Leg.credit(commissionAccount.id(),
                    PLATFORM_LEDGER_USER_ID, commissionAmount));
        }
        WalletPosting.post(walletRepository, idGenerator, bizNo, LedgerEntry.RefType.SETTLE,
                errandId, legs);
        // 仲裁支持跑腿：跑腿无过错，按正常结算计分（同事务）
        creditRepository.applyEvent(new CreditEvent(
                idGenerator.nextId(), CreditEvent.settleBizNo(errandId), errand.grabberId(),
                CreditEventType.SETTLE, CreditEventType.SETTLE.delta(), "ERRAND", errandId,
                Instant.now()));
        fundEventOutbox.append(new FundEventOutboxWriter.FundEvent(
                bizNo, "ARBITRATED", errandId, errand.publisherId(), errand.grabberId(),
                runnerAmount.cents(), commissionCents));
        if (auditRepository != null) {
            auditRepository.record(bizNo, "ARBITRATE", errandId, operatorId,
                    String.format("{\"favor\":\"RUNNER\",\"amount\":%d}", escrow.amount().cents()),
                    true, null);
        }
        return true;
    }

    /**
     * 部分分账：托管总额 = 跑腿税前 gross = (跑腿净额 + 佣金) + 发单人退款。
     *
     * <ul>
     *   <li>流水：DEBIT 本任务托管户 total；CREDIT 跑腿 USER net；CREDIT 本任务佣金户 commission；
     *       CREDIT 发单人 USER refund（为 0 时省略该腿）。</li>
     *   <li>业务号 arbitrate:{errandId}，与全额 settle/refund 分开幂等。</li>
     *   <li>同一事务写 arbitration_record 并把 dispute 收敛为 RESOLVED。</li>
     * </ul>
     *
     * @param runnerGrossCents 判给跑腿一侧的税前金额，必须严格位于 (0, 托管总额)
     * @return false 表示任务/托管单状态已变（幂等或冲突），此时未动任何资金
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean settleSplitFromDispute(Errand errand, EscrowOrder escrow, DisputeCase dispute,
                                           long runnerGrossCents, long operatorId, String reason) {
        if (disputeRepository == null) {
            throw new IllegalStateException("争议模块未装配，不能执行 SPLIT 裁决");
        }
        long errandId = errand.id();
        long total = escrow.amount().cents();
        ArbitrationSplitCalculator.Split split =
                ArbitrationSplitCalculator.split(total, runnerGrossCents, commissionRate);
        String bizNo = ArbitrationRecord.splitBizNo(errandId);

        if (errandRepository.casSettleFromDispute(errandId, errand.version()) == 0) {
            log.info("SPLIT 裁决幂等：errand 已非 DISPUTED errandId={}", errandId);
            return false;
        }
        if (walletRepository.casEscrowStatus(errand.campusId(), errandId,
                EscrowOrder.EscrowStatus.HELD, EscrowOrder.EscrowStatus.RELEASED) == 0) {
            log.info("SPLIT 裁决冲突：escrow 已非 HELD errandId={}", errandId);
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            return false;
        }
        errandRepository.appendStatusLog(errandId, ErrandStatus.DISPUTED, ErrandStatus.SETTLED,
                errand.round(), operatorId);

        WalletAccount escrowAccount = walletRepository
                .findByOwner(errandId, AccountType.ESCROW)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND, "escrow=" + errandId));
        WalletAccount runnerAccount = walletRepository
                .findByOwner(errand.grabberId(), AccountType.USER)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                        "runner=" + errand.grabberId()));
        WalletAccount commissionAccount = walletRepository
                .findByOwner(errandId, AccountType.COMMISSION)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                        "commission=" + errandId));
        WalletAccount publisherAccount = walletRepository
                .findByOwner(errand.publisherId(), AccountType.USER)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                        "publisher=" + errand.publisherId()));

        List<WalletPosting.Leg> legs = new ArrayList<>();
        legs.add(WalletPosting.Leg.debit(escrowAccount.id(), errand.publisherId(), escrow.amount()));
        legs.add(WalletPosting.Leg.credit(runnerAccount.id(), errand.grabberId(),
                Money.ofCents(split.runnerNetCents())));
        if (split.commissionCents() > 0) {
            legs.add(WalletPosting.Leg.credit(commissionAccount.id(), PLATFORM_LEDGER_USER_ID,
                    Money.ofCents(split.commissionCents())));
        }
        if (split.publisherRefundCents() > 0) {
            legs.add(WalletPosting.Leg.credit(publisherAccount.id(), errand.publisherId(),
                    Money.ofCents(split.publisherRefundCents())));
        }
        WalletPosting.post(walletRepository, idGenerator, bizNo, LedgerEntry.RefType.SETTLE,
                errandId, legs);

        ArbitrationRecord record = new ArbitrationRecord(
                idGenerator.nextId(), dispute.id(), errandId, operatorId, ArbitrationFavor.SPLIT,
                split.runnerGrossCents(), split.runnerNetCents(), split.commissionCents(),
                split.publisherRefundCents(), truncate(reason), bizNo, Instant.now());
        boolean inserted = disputeRepository.insertArbitrationRecord(record);
        boolean resolved = disputeRepository.resolve(dispute.id());
        if (!inserted || !resolved) {
            // 唯一键冲突/争议已终态说明与本次资金动作不一致；回滚整笔，避免重复入账。
            throw new IllegalStateException("SPLIT 裁决记录/争议状态异常，回滚资金 "
                    + "errandId=" + errandId + " inserted=" + inserted + " resolved=" + resolved);
        }

        fundEventOutbox.append(new FundEventOutboxWriter.FundEvent(
                bizNo, "ARBITRATED_SPLIT", errandId, errand.publisherId(), errand.grabberId(),
                split.runnerNetCents(), split.commissionCents()));
        if (auditRepository != null) {
            auditRepository.record(bizNo, "ARBITRATE_SPLIT", errandId, operatorId,
                    String.format("{\"disputeId\":%d,\"favor\":\"SPLIT\",\"runnerGross\":%d}",
                            dispute.id(), runnerGrossCents), true, null);
        }
        return true;
    }

    /** 事件通知与实际过账共用同一个净额算法（与普通结算完全一致）。 */
    public long runnerNetCents(long totalCents) {
        return totalCents - CommissionCalculator.commissionCents(totalCents, commissionRate);
    }

    private static String truncate(String reason) {
        if (reason == null) {
            return null;
        }
        String trimmed = reason.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= MAX_REASON_CHARS
                ? trimmed : trimmed.substring(0, MAX_REASON_CHARS);
    }
}
