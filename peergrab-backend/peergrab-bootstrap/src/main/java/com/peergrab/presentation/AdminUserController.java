package com.peergrab.presentation;

import com.peergrab.application.usecase.admin.AdminAuditUseCase;
import com.peergrab.application.usecase.identity.StudentVerificationUseCase;
import com.peergrab.application.usecase.security.ActorRolePolicy;
import com.peergrab.domain.identity.model.StudentVerification;
import com.peergrab.domain.identity.ports.UserDirectoryPort;
import com.peergrab.presentation.auth.CurrentUser;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理员：学生认证审核。
 *
 * <p>三层权限：AuthInterceptor 解析身份 -> 本控制器 requireAdmin（ADMIN 角色）-> 审核用例做状态 CAS。
 * 路径独立于用户自助接口，避免普通用户误触。</p>
 *
 * <p>契约：前端统一调用 {@code POST /api/admin/student-verifications/{id}/review}
 * 并传 {@code {"decision":"APPROVE"|"REJECT","reason":"..."}}；旧的
 * {@code /approve}、{@code /reject} 两个端点保留以兼容既有客户端。</p>
 */
@RestController
@RequestMapping("/api/admin/student-verifications")
public class AdminUserController {

    private final StudentVerificationUseCase useCase;
    private final ActorRolePolicy rolePolicy;
    private final UserDirectoryPort userDirectory;
    private final AdminAuditUseCase audit;

    public AdminUserController(StudentVerificationUseCase useCase, ActorRolePolicy rolePolicy,
                               UserDirectoryPort userDirectory, AdminAuditUseCase audit) {
        this.useCase = useCase;
        this.rolePolicy = rolePolicy;
        this.userDirectory = userDirectory;
        this.audit = audit;
    }

    public record ReviewRequest(String comment) {
    }

    /** 前端统一审核契约：decision=APPROVE|REJECT，reason 为审核意见（驳回必填）。 */
    public record ReviewDecisionRequest(String decision, String reason) {
    }

    @GetMapping
    public Result<Map<String, Object>> list(@RequestParam(value = "status", defaultValue = "PENDING") String status,
                                            @RequestParam(value = "page", defaultValue = "0") int page,
                                            @RequestParam(value = "size", defaultValue = "20") int size) {
        rolePolicy.requireAdmin(CurrentUser.get());
        List<StudentVerification> items = useCase.listByStatus(status, page, size);
        List<Map<String, Object>> views = new java.util.ArrayList<>();
        for (StudentVerification item : items) {
            Map<String, Object> view = new LinkedHashMap<>(toView(item));
            userDirectory.findById(item.userId()).ifPresent(profile -> {
                view.put("username", profile.username());
                view.put("displayName", profile.nickname());
            });
            views.add(view);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", views);
        data.put("page", Math.max(0, page));
        data.put("size", Math.min(Math.max(1, size), 100));
        data.put("nextCursor", "");
        return Result.ok(data);
    }

    /** 前端统一入口：{decision, reason}。 */
    @PostMapping("/{id}/review")
    public Result<Map<String, Object>> review(@PathVariable long id,
                                              @RequestBody(required = false) ReviewDecisionRequest req) {
        long reviewer = CurrentUser.get();
        rolePolicy.requireAdmin(reviewer);
        if (req == null || req.decision() == null || req.decision().isBlank()) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "decision 必填（APPROVE/REJECT）");
        }
        StudentVerification updated = useCase.review(reviewer, id, req.decision(), req.reason());
        auditRecord(reviewer, updated, req.reason());
        return Result.ok(toView(updated));
    }

    @PostMapping("/{id}/approve")
    public Result<Map<String, Object>> approve(@PathVariable long id,
                                               @RequestBody(required = false) ReviewRequest req) {
        long reviewer = CurrentUser.get();
        rolePolicy.requireAdmin(reviewer);
        StudentVerification updated = useCase.review(reviewer, id, "APPROVE",
                req == null ? null : req.comment());
        auditRecord(reviewer, updated, req == null ? null : req.comment());
        return Result.ok(toView(updated));
    }

    @PostMapping("/{id}/reject")
    public Result<Map<String, Object>> reject(@PathVariable long id,
                                              @RequestBody(required = false) ReviewRequest req) {
        long reviewer = CurrentUser.get();
        rolePolicy.requireAdmin(reviewer);
        StudentVerification updated = useCase.review(reviewer, id, "REJECT",
                req == null ? null : req.comment());
        auditRecord(reviewer, updated, req == null ? null : req.comment());
        return Result.ok(toView(updated));
    }

    private void auditRecord(long reviewer, StudentVerification verification, String reason) {
        audit.record(reviewer,
                "STUDENT_VERIFICATION_" + verification.status().name(),
                "STUDENT_VERIFICATION", verification.id(),
                Map.of("userId", verification.userId(), "status", verification.status().name(),
                        "reason", reason == null ? "" : reason));
    }

    private static Map<String, Object> toView(StudentVerification verification) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", verification.id());
        view.put("userId", verification.userId());
        view.put("campusId", verification.campusId());
        view.put("realName", verification.realName());
        view.put("studentNo", verification.studentNo());
        view.put("school", verification.school());
        view.put("college", verification.school());
        view.put("evidenceFileId", verification.evidenceFileId());
        view.put("evidenceUrl", verification.evidenceFileId() == null
                ? null : "/api/files/" + verification.evidenceFileId());
        view.put("status", verification.status().name());
        view.put("reviewerId", verification.reviewerId());
        view.put("reviewComment", verification.reviewComment());
        view.put("reviewedAt", verification.reviewedAt() == null ? null : verification.reviewedAt().toString());
        view.put("createdAt", verification.createdAt() == null ? null : verification.createdAt().toString());
        view.put("submittedAt", verification.createdAt() == null ? null : verification.createdAt().toString());
        return view;
    }
}
