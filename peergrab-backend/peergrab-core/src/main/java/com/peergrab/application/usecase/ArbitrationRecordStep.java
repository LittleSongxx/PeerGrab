package com.peergrab.application.usecase;

import com.peergrab.application.usecase.dispute.ArbitrationSplitCalculator;
import com.peergrab.domain.dispute.model.ArbitrationRecord;
import com.peergrab.domain.dispute.model.DisputeCase;
import com.peergrab.domain.dispute.ports.DisputeRepository;
import com.peergrab.domain.errand.model.ArbitrationFavor;
import com.peergrab.domain.wallet.model.LedgerEntry;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * 仲裁裁决记录 + 争议状态收敛的事务步骤。
 *
 * <p>为什么单独一个 Bean：{@code @Transactional} 同类自调用会失效（P1/P2 踩过两次）。
 *
 * <p>全额 RUNNER / PUBLISHER 的资金步骤仍由既有 settle/refund 路径完成，本步骤只补
 * “裁决记录 + 争议 RESOLVED”；SPLIT 的资金与记录在 {@link ArbitrateSettleStep}
 * 的同一个事务里完成，不调用本步骤。
 */
@Component
public class ArbitrationRecordStep {

    /** fund_audit_log.reason / arbitration_record.reason 的长度上限。 */
    private static final int MAX_REASON_CHARS = 500;

    private final DisputeRepository disputeRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final double commissionRate;

    public ArbitrationRecordStep(DisputeRepository disputeRepository,
                                 SnowflakeIdGenerator idGenerator,
                                 @Value("${peergrab.settle.commission-rate:0.05}") double commissionRate) {
        this.disputeRepository = disputeRepository;
        this.idGenerator = idGenerator;
        this.commissionRate = CommissionCalculator.requireValidRate(commissionRate);
    }

    /**
     * 补写全额裁决记录并收敛争议状态。幂等：唯一键冲突返回 false，不抛异常。
     *
     * @return true 表示本次真正写入裁决记录；false 表示已存在（重放）
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean complete(DisputeCase dispute, ArbitrationFavor favor, long totalCents,
                            String reason, long arbitratorId) {
        if (favor == null) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "favor 不能为空");
        }
        long gross;
        long commission;
        long net;
        long refund;
        String bizNo;
        switch (favor) {
            case RUNNER -> {
                gross = totalCents;
                commission = CommissionCalculator.commissionCents(totalCents, commissionRate);
                net = gross - commission;
                refund = 0L;
                bizNo = LedgerEntry.settleBizNo(dispute.errandId());
            }
            case PUBLISHER -> {
                gross = 0L;
                commission = 0L;
                net = 0L;
                refund = totalCents;
                bizNo = LedgerEntry.refundBizNo(dispute.errandId());
            }
            case SPLIT -> {
                // SPLIT 的金额需要 runnerAmountCents；本步骤只接收全额分支，防止口径漂移。
                throw new BizException(ErrorCode.ARBITRATION_SPLIT_INVALID,
                        "SPLIT 裁决必须走 settleSplitFromDispute 的原子资金步骤");
            }
            default -> throw new BizException(ErrorCode.INVALID_ARGUMENT, "未知 favor=" + favor);
        }
        ArbitrationRecord record = new ArbitrationRecord(
                idGenerator.nextId(), dispute.id(), dispute.errandId(), arbitratorId, favor,
                gross, net, commission, refund, truncate(reason), bizNo, Instant.now());
        boolean inserted = disputeRepository.insertArbitrationRecord(record);
        disputeRepository.resolve(dispute.id());
        return inserted;
    }

    static String truncate(String reason) {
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
