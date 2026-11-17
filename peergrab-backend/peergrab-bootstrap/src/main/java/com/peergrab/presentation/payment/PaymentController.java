package com.peergrab.presentation.payment;

import com.peergrab.application.usecase.query.QueryPaymentsUseCase;
import com.peergrab.application.usecase.RechargeUseCase;
import com.peergrab.application.usecase.RequestWithdrawUseCase;
import com.peergrab.domain.payment.model.RechargeOrder;
import com.peergrab.domain.payment.model.WithdrawRequest;
import com.peergrab.presentation.auth.CurrentUser;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户侧支付接口：充值 + 提现申请 + 订单查询。
 *
 * <p>与前端契约（Phase 9）保持一致：
 * {@code POST/GET /api/wallet/recharges}、{@code POST/GET /api/wallet/withdrawals}。
 * 所有金额单位为分；雪花 ID 由全局 Jackson 配置序列化为字符串，前端不丢精度。</p>
 */
@RestController
@RequestMapping("/api/wallet")
public class PaymentController {

    private final RechargeUseCase rechargeUseCase;
    private final RequestWithdrawUseCase requestWithdrawUseCase;
    private final QueryPaymentsUseCase queryPaymentsUseCase;

    public PaymentController(RechargeUseCase rechargeUseCase,
                             RequestWithdrawUseCase requestWithdrawUseCase,
                             QueryPaymentsUseCase queryPaymentsUseCase) {
        this.rechargeUseCase = rechargeUseCase;
        this.requestWithdrawUseCase = requestWithdrawUseCase;
        this.queryPaymentsUseCase = queryPaymentsUseCase;
    }

    public record RechargeRequest(long amountCents, String requestId) {}

    /** 与领域模型 {@link WithdrawRequest} 区分：这是 HTTP 入参 DTO。 */
    public record WithdrawApplyRequest(long amountCents, String requestId) {}

    @PostMapping("/recharges")
    public Result<Map<String, Object>> recharge(@RequestBody RechargeRequest body) {
        long userId = CurrentUser.get();
        RechargeUseCase.Result result = rechargeUseCase.recharge(
                userId, body.amountCents(), body.requestId());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderId", String.valueOf(result.orderId()));
        data.put("bizNo", result.bizNo());
        data.put("amountCents", result.amountCents());
        data.put("status", result.status());
        data.put("channelTradeNo", result.channelTradeNo() == null ? "" : result.channelTradeNo());
        data.put("id", String.valueOf(result.orderId()));
        data.put("userId", String.valueOf(userId));
        data.put("account", "MOCK");
        data.put("note", "");
        return Result.ok(data);
    }

    @GetMapping("/recharges")
    public Result<List<Map<String, Object>>> recharges(@RequestParam(defaultValue = "0") int page,
                                                       @RequestParam(defaultValue = "20") int size) {
        long userId = CurrentUser.get();
        return Result.ok(queryPaymentsUseCase.recharges(userId, page, size).stream()
                .map(PaymentController::rechargeView)
                .toList());
    }

    @PostMapping("/withdrawals")
    public Result<Map<String, Object>> requestWithdraw(@RequestBody WithdrawApplyRequest body) {
        long userId = CurrentUser.get();
        RequestWithdrawUseCase.Result result = requestWithdrawUseCase.request(
                userId, body.amountCents(), body.requestId());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("withdrawId", String.valueOf(result.withdrawId()));
        data.put("bizNo", result.bizNo());
        data.put("amountCents", result.amountCents());
        data.put("status", result.status());
        data.put("id", String.valueOf(result.withdrawId()));
        data.put("userId", String.valueOf(userId));
        data.put("account", "MOCK");
        data.put("note", "");
        return Result.ok(data);
    }

    @GetMapping("/withdrawals")
    public Result<List<Map<String, Object>>> withdrawals(@RequestParam(defaultValue = "0") int page,
                                                         @RequestParam(defaultValue = "20") int size) {
        long userId = CurrentUser.get();
        return Result.ok(queryPaymentsUseCase.withdrawals(userId, page, size).stream()
                .map(PaymentController::withdrawView)
                .toList());
    }

    static Map<String, Object> rechargeView(RechargeOrder order) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("orderId", String.valueOf(order.id()));
        row.put("id", String.valueOf(order.id()));
        row.put("userId", String.valueOf(order.userId()));
        row.put("account", "MOCK");
        row.put("note", "");
        row.put("bizNo", order.bizNo());
        row.put("amountCents", order.amount().cents());
        row.put("status", order.status().name());
        row.put("channel", order.channel());
        row.put("channelTradeNo", order.channelTradeNo() == null ? "" : order.channelTradeNo());
        row.put("createdAt", order.createdAt() == null ? "" : order.createdAt().toString());
        row.put("paidAt", order.paidAt() == null ? "" : order.paidAt().toString());
        return row;
    }

    static Map<String, Object> withdrawView(WithdrawRequest request) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("withdrawId", String.valueOf(request.id()));
        row.put("id", String.valueOf(request.id()));
        row.put("userId", String.valueOf(request.userId()));
        row.put("account", "MOCK");
        row.put("note", request.reviewComment() == null ? "" : request.reviewComment());
        row.put("bizNo", request.bizNo());
        row.put("amountCents", request.amount().cents());
        row.put("status", request.status().name());
        row.put("reviewerId", request.reviewerId() == null ? "" : String.valueOf(request.reviewerId()));
        row.put("reviewComment", request.reviewComment() == null ? "" : request.reviewComment());
        row.put("createdAt", request.createdAt() == null ? "" : request.createdAt().toString());
        row.put("reviewedAt", request.reviewedAt() == null ? "" : request.reviewedAt().toString());
        return row;
    }
}
