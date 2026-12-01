package com.peergrab.core.model.payment;

import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;

import java.time.Instant;

/**
 * 提现申请（管理员审核）。
 *
 * <p>请求阶段：available -> frozen + wallet_hold(HELD)；
 * 审核通过：frozen 转出到 PLATFORM 账户（RELEASED）；
 * 审核拒绝 / 超时取消：frozen 退回 available（REFUNDED）。
 * 审批将申请推进到 PAYING，由渠道处理结果决定最终状态。</p>
 */
public record WithdrawRequest(long id, String bizNo, long userId, Money amount, Status status,
                              Long reviewerId, String reviewComment,
                              Instant createdAt, Instant reviewedAt) {

    public enum Status { PENDING, PAYING, APPROVED, REJECTED, CANCELLED, FAILED }

    public WithdrawRequest {
        if (amount == null || amount.cents() <= 0) {
            throw new IllegalArgumentException("提现金额必须为正");
        }
    }

    public static WithdrawRequest pending(long id, String bizNo, long userId, Money amount,
                                          Instant createdAt) {
        return new WithdrawRequest(id, bizNo, userId, amount, Status.PENDING, null, null, createdAt, null);
    }

    public WithdrawRequest approve(long reviewerId, String comment, Instant at) {
        requirePending();
        return new WithdrawRequest(id, bizNo, userId, amount, Status.APPROVED,
                reviewerId, comment, createdAt, at);
    }

    public WithdrawRequest reject(long reviewerId, String comment, Instant at) {
        requirePending();
        return new WithdrawRequest(id, bizNo, userId, amount, Status.REJECTED,
                reviewerId, comment, createdAt, at);
    }

    /** 超时未审核：系统取消并按拒绝路径解冻（reviewer 为空）。 */
    public WithdrawRequest cancel(String comment, Instant at) {
        requirePending();
        return new WithdrawRequest(id, bizNo, userId, amount, Status.CANCELLED,
                null, comment, createdAt, at);
    }

    public boolean pending() {
        return status == Status.PENDING;
    }

    /** 终态判断用于幂等返回：重复审批同一申请返回上次结果而不是再次动钱。 */
    public boolean terminal() {
        return status != Status.PENDING && status != Status.PAYING;
    }

    private void requirePending() {
        if (status != Status.PENDING) {
            throw new BizException(ErrorCode.WITHDRAW_NOT_PENDING, "提现单状态=" + status);
        }
    }
}
