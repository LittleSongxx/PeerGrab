package com.peergrab.application.usecase.query;

import com.peergrab.domain.payment.model.RechargeOrder;
import com.peergrab.domain.payment.model.WithdrawRequest;
import com.peergrab.domain.payment.ports.PaymentRepository;
import org.springframework.stereotype.Service;

import java.util.List;

/** 充值单 / 提现申请读模型：用户看自己的，管理员看待审核队列。 */
@Service
public class QueryPaymentsUseCase {

    private static final int MAX_PAGE_SIZE = 50;

    private final PaymentRepository payments;

    public QueryPaymentsUseCase(PaymentRepository payments) {
        this.payments = payments;
    }

    public List<RechargeOrder> recharges(long userId, int page, int size) {
        return payments.listRecharges(userId, clampSize(size), Math.max(0, page) * clampSize(size));
    }

    public long rechargeCount(long userId) {
        return payments.countRecharges(userId);
    }

    public List<WithdrawRequest> withdrawals(long userId, int page, int size) {
        int normalized = clampSize(size);
        return payments.listWithdrawsByUser(userId, normalized, Math.max(0, page) * normalized);
    }

    public long withdrawCount(long userId) {
        return payments.countWithdrawsByUser(userId);
    }

    /** 管理员队列：默认 PENDING，按创建时间升序（先到先审）。 */
    public List<WithdrawRequest> withdrawalsByStatus(WithdrawRequest.Status status, int limit) {
        return payments.listWithdrawsByStatus(status, clampSize(limit));
    }

    private static int clampSize(int size) {
        return Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
    }
}
