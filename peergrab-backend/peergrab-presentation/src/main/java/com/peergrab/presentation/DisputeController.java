package com.peergrab.presentation;

import com.peergrab.application.usecase.dispute.DisputeQueryUseCase;
import com.peergrab.application.usecase.dispute.SubmitDisputeEvidenceUseCase;
import com.peergrab.domain.dispute.model.DisputeEvidence;
import com.peergrab.presentation.auth.CurrentUser;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 任务维度的争议接口（交易双方可见）。
 *
 * <ul>
 *   <li>GET  /api/errands/{id}/dispute —— 争议详情（争议单 + 证据 + 裁决记录）；</li>
 *   <li>POST /api/errands/{id}/dispute/evidence —— 提交证据 {@code {fileId?, content?}}。</li>
 * </ul>
 *
 * <p>发起争议仍走既有的 {@code POST /api/errands/{id}/dispute}（ErrandController），
 * 本控制器只负责“已有争议”的读取与证据提交；三方可见性由 DisputeQueryUseCase 校验。
 */
@RestController
@RequestMapping("/api/errands")
public class DisputeController {

    private final DisputeQueryUseCase queryUseCase;
    private final SubmitDisputeEvidenceUseCase evidenceUseCase;

    public DisputeController(DisputeQueryUseCase queryUseCase,
                             SubmitDisputeEvidenceUseCase evidenceUseCase) {
        this.queryUseCase = queryUseCase;
        this.evidenceUseCase = evidenceUseCase;
    }

    @GetMapping("/{errandId}/dispute")
    public Result<Map<String, Object>> detail(@PathVariable long errandId) {
        try {
            return Result.ok(DisputeViewMapper.fullView(
                    queryUseCase.byErrand(errandId, CurrentUser.get())));
        } catch (BizException e) {
            if (e.code() == ErrorCode.DISPUTE_NOT_FOUND) {
                return Result.ok(null);
            }
            throw e;
        }
    }

    /** 兼容前端契约：description/fileUrl/fileName；后端仍支持 fileId/content。 */
    public record EvidenceRequest(Object fileId, String content,
                                  String description, String fileUrl, String fileName) {
    }

    @PostMapping("/{errandId}/dispute/evidence")
    public Result<Map<String, Object>> submitEvidence(@PathVariable long errandId,
                                                      @RequestBody(required = false) EvidenceRequest req) {
        Long fileId = toFileId(req == null ? null : req.fileId());
        if (fileId == null && req != null && req.fileUrl() != null) {
            fileId = parseFileId(req.fileUrl());
        }
        String content = req == null ? null : (req.content() != null ? req.content() : req.description());
        DisputeEvidence evidence = evidenceUseCase.submit(
                errandId, CurrentUser.get(), fileId, content);
        return Result.ok(DisputeViewMapper.evidenceView(evidence));
    }

    /** 证据列表：与争议详情返回同一份数据，单独开放给前端证据时间线。 */
    @GetMapping("/{errandId}/dispute/evidence")
    public Result<List<Map<String, Object>>> listEvidence(@PathVariable long errandId) {
        var view = queryUseCase.byErrand(errandId, CurrentUser.get());
        return Result.ok(view.evidence().stream().map(DisputeViewMapper::evidenceView).toList());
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

    private static Long toFileId(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.longValue();
        }
        String text = String.valueOf(raw).strip();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "fileId 非法: " + raw);
        }
    }
}
