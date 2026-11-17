package com.peergrab.domain.dispute.model;

import com.peergrab.domain.errand.model.ArbitrationFavor;

import java.time.Instant;

/**
 * 仲裁裁决记录（一争议一条，uk_arbitration_dispute / uk_arbitration_biz 双重幂等）。
 *
 * <p>字段口径：runnerGross 是判给跑腿这一侧的税前金额（SPLIT 时介于 0 与托管总额之间）；
 * commission = floor(runnerGross * 费率)；runnerNet = runnerGross - commission；
 * publisherRefund = 托管总额 - runnerGross。三者相加恒等于托管总额。</p>
 */
public record ArbitrationRecord(
        long id,
        long disputeId,
        long errandId,
        long arbitratorId,
        ArbitrationFavor favor,
        long runnerGrossCents,
        long runnerNetCents,
        long commissionCents,
        long publisherRefundCents,
        String reason,
        String bizNo,
        Instant createdAt) {

    /** 部分分账使用独立业务号，避免与全额 settle/refund 的幂等键混用。 */
    public static String splitBizNo(long errandId) {
        return "arbitrate:" + errandId;
    }
}
