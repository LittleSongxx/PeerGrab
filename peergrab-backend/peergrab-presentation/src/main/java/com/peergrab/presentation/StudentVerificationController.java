package com.peergrab.presentation;

import com.peergrab.application.usecase.identity.StudentVerificationUseCase;
import com.peergrab.domain.identity.model.StudentVerification;
import com.peergrab.presentation.auth.CurrentUser;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 学生认证：本人提交 / 查询自己的认证状态。
 * 管理员审核入口在 AdminUserController（/api/admin/student-verifications）。
 */
@RestController
@RequestMapping("/api/student-verifications")
public class StudentVerificationController {

    private final StudentVerificationUseCase useCase;

    public StudentVerificationController(StudentVerificationUseCase useCase) {
        this.useCase = useCase;
    }

    /**
     * 兼容两套前端字段：school/evidenceFileId（后端契约）与
     * college/evidenceUrl（Phase 9 前端契约）；campusId 由服务端从当前用户读取。
     */
    public record SubmitRequest(String realName, String studentNo, String school,
                                Long evidenceFileId, BigDecimal gpsLat, BigDecimal gpsLng,
                                String college, String evidenceUrl, Long campusId) {
    }

    @PostMapping
    public Result<Map<String, Object>> submit(@RequestBody SubmitRequest req) {
        String school = req == null ? null : (req.school() != null ? req.school() : req.college());
        Long evidenceFileId = req == null ? null : req.evidenceFileId();
        if (evidenceFileId == null && req != null && req.evidenceUrl() != null) {
            evidenceFileId = parseFileId(req.evidenceUrl());
        }
        long id = useCase.submit(CurrentUser.get(), new StudentVerificationUseCase.SubmitCommand(
                req == null ? null : req.realName(),
                req == null ? null : req.studentNo(),
                school,
                evidenceFileId,
                req == null ? null : req.gpsLat(),
                req == null ? null : req.gpsLng()));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("fileId", id);
        data.put("status", StudentVerification.Status.PENDING.name());
        return Result.ok(data);
    }

    private static Long parseFileId(String url) {
        if (url == null || url.isBlank()) return null;
        String text = url.trim();
        int query = text.indexOf('?');
        if (query >= 0) text = text.substring(0, query);
        int slash = text.lastIndexOf('/');
        if (slash < 0 || slash == text.length() - 1) return null;
        try {
            return Long.parseLong(text.substring(slash + 1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @GetMapping
    public Result<Map<String, Object>> mine() {
        Map<String, Object> data = new LinkedHashMap<>();
        var mine = useCase.mine(CurrentUser.get());
        if (mine.isEmpty()) {
            data.put("status", "NONE");
            return Result.ok(data);
        }
        StudentVerification verification = mine.get();
        data.put("id", verification.id());
        data.put("status", verification.status().name());
        data.put("realName", verification.realName());
        data.put("studentNo", verification.studentNo());
        data.put("school", verification.school());
        data.put("college", verification.school());
        data.put("evidenceFileId", verification.evidenceFileId());
        data.put("evidenceUrl", verification.evidenceFileId() == null
                ? null : "/api/files/" + verification.evidenceFileId());
        data.put("reviewComment", verification.reviewComment());
        data.put("reviewedAt", verification.reviewedAt() == null ? null : verification.reviewedAt().toString());
        data.put("createdAt", verification.createdAt() == null ? null : verification.createdAt().toString());
        data.put("submittedAt", verification.createdAt() == null ? null : verification.createdAt().toString());
        return Result.ok(data);
    }
}
