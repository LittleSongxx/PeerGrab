package com.peergrab.application.usecase.dispute;

import com.peergrab.application.usecase.CommissionCalculator;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;

/**
 * 部分分账（SPLIT）的唯一金额算法。
 *
 * <p>口径：runnerGross 是判给跑腿一侧的税前金额，必须严格落在 (0, total) 开区间；
 * commission = floor(runnerGross × 费率)，runnerNet = runnerGross − commission，
 * publisherRefund = total − runnerGross。三者相加恒等于托管总额。
 *
 * <p>不在这里做余额/状态校验——那是事务步骤的职责；这里只负责“金额是否合法、怎么分”。
 */
public final class ArbitrationSplitCalculator {

    private ArbitrationSplitCalculator() {
    }

    public record Split(long runnerGrossCents, long runnerNetCents,
                        long commissionCents, long publisherRefundCents) {
    }

    /** 只校验 runnerGross 的区间；用于先于事务拒绝非法参数。 */
    public static void validate(long totalCents, Long runnerGrossCents) {
        if (totalCents <= 0) {
            throw new BizException(ErrorCode.ARBITRATION_SPLIT_INVALID,
                    "托管金额必须大于 0 total=" + totalCents);
        }
        if (runnerGrossCents == null) {
            throw new BizException(ErrorCode.ARBITRATION_SPLIT_INVALID,
                    "SPLIT 必须提供 runnerAmountCents");
        }
        if (runnerGrossCents <= 0 || runnerGrossCents >= totalCents) {
            throw new BizException(ErrorCode.ARBITRATION_SPLIT_INVALID,
                    "SPLIT 金额必须严格位于 (0, 托管总额) 之间 total=" + totalCents
                            + " runnerGross=" + runnerGrossCents);
        }
    }

    /** 校验并计算四元组；把“佣金/净额/退款”的舍入口径收敛到一处。 */
    public static Split split(long totalCents, Long runnerGrossCents, double commissionRate) {
        validate(totalCents, runnerGrossCents);
        long gross = runnerGrossCents;
        long commission = CommissionCalculator.commissionCents(gross, commissionRate);
        long net = gross - commission;
        long refund = totalCents - gross;
        return new Split(gross, net, commission, refund);
    }
}
