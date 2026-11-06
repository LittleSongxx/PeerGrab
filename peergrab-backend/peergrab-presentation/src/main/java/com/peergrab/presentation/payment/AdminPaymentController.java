package com.peergrab.presentation.payment;

import com.peergrab.application.usecase.admin.AdminAuditUseCase;
import com.peergrab.application.usecase.ApproveWithdrawUseCase;
import com.peergrab.application.usecase.query.QueryPaymentsUseCase;
import com.peergrab.application.usecase.security.ActorRolePolicy;
import com.peergrab.application.usecase.RejectWithdrawUseCase;
import com.peergrab.domain.identity.ports.UserDirectoryPort;
import com.peergrab.domain.payment.model.WithdrawRequest;
import com.peergrab.presentation.auth.CurrentUser;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理员提现审核接口（前端 Phase 9 契约）：{@code /api/admin/withdrawals}。
 *
 * <p>权限：{@link ActorRolePolicy#requireAdmin(long)} 基于 user_role 表校验 ADMIN
 * （身份拦截器只负责认证，授权在这里做）；审核动作在应用层做状态 CAS + 幂等，
 * 重复点击不会重复动钱。</p>
 */
@RestController
@RequestMapping("/api/admin/withdrawals")
public class AdminPaymentController {

    private final ApproveWithdrawUseCase approveWithdrawUseCase;
    private final RejectWithdrawUseCase rejectWithdrawUseCase;
    private final QueryPaymentsUseCase queryPaymentsUseCase;
    private final ActorRolePolicy rolePolicy;
    private final UserDirectoryPort userDirectory;
    private final AdminAuditUseCase audit;

    public AdminPaymentController(ApproveWithdrawUseCase approveWithdrawUseCase,
                                  RejectWithdrawUseCase rejectWithdrawUseCase,
                                  QueryPaymentsUseCase queryPaymentsUseCase,
                                  ActorRolePolicy rolePolicy,
                                  UserDirectoryPort userDirectory,
                                  AdminAuditUseCase audit) {
        this.approveWithdrawUseCase = approveWithdrawUseCase;
        this.rejectWithdrawUseCase = rejectWithdrawUseCase;
        this.queryPaymentsUseCase = queryPaymentsUseCase;
        this.rolePolicy = rolePolicy;
        this.userDirectory = userDirectory;
        this.audit = audit;
    }

    public record ReviewRequest(String comment) {}

    @GetMapping
    public Result<Map<String, Object>> list(@RequestParam(defaultValue = "PENDING") String status,
                                            @RequestParam(defaultValue = "50") int size) {
        rolePolicy.requireAdmin(CurrentUser.get());
        WithdrawRequest.Status parsed = parseStatus(status);
        List<WithdrawRequest> rows = queryPaymentsUseCase.withdrawalsByStatus(parsed, size);
        List<Map<String, Object>> views = new java.util.ArrayList<>();
        for (WithdrawRequest row : rows) {
            Map<String, Object> view = new LinkedHashMap<>(PaymentController.withdrawView(row));
            userDirectory.findById(row.userId()).ifPresent(profile -> {
                view.put("username", profile.username());
                view.put("displayName", profile.nickname());
            });
            views.add(view);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", views);
        data.put("status", parsed.name());
        data.put("nextCursor", "");
        return Result.ok(data);
    }

    @PostMapping("/{id}/approve")
    public Result<Map<String, Object>> approve(@PathVariable long id,
                                               @RequestBody(required = false) ReviewRequest body) {
        long adminId = CurrentUser.get();
        rolePolicy.requireAdmin(adminId);
        ApproveWithdrawUseCase.Result result = approveWithdrawUseCase.approve(
                adminId, id, body == null ? null : body.comment());
        audit.record(adminId, "WITHDRAW_APPROVE", "WITHDRAW_REQUEST", id,
                Map.of("status", result.status(), "comment", body == null || body.comment() == null ? "" : body.comment()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("withdrawId", String.valueOf(result.withdrawId()));
        data.put("status", result.status());
        return Result.ok(data);
    }

    @PostMapping("/{id}/reject")
    public Result<Map<String, Object>> reject(@PathVariable long id,
                                              @RequestBody(required = false) ReviewRequest body) {
        long adminId = CurrentUser.get();
        rolePolicy.requireAdmin(adminId);
        RejectWithdrawUseCase.Result result = rejectWithdrawUseCase.reject(
                adminId, id, body == null ? null : body.comment());
        audit.record(adminId, "WITHDRAW_REJECT", "WITHDRAW_REQUEST", id,
                Map.of("status", result.status(), "comment", body == null || body.comment() == null ? "" : body.comment()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("withdrawId", String.valueOf(result.withdrawId()));
        data.put("status", result.status());
        return Result.ok(data);
    }

    private static WithdrawRequest.Status parseStatus(String status) {
        try {
            return WithdrawRequest.Status.valueOf(status.trim().toUpperCase());
        } catch (RuntimeException e) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "status=" + status);
        }
    }
}
