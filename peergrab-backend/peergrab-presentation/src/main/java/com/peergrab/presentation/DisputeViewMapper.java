package com.peergrab.presentation;

import com.peergrab.application.usecase.dispute.DisputeQueryUseCase;
import com.peergrab.application.usecase.dispute.DisputeQueryUseCase.DisputeSummary;
import com.peergrab.application.usecase.dispute.DisputeQueryUseCase.DisputeView;
import com.peergrab.domain.dispute.model.ArbitrationRecord;
import com.peergrab.domain.dispute.model.DisputeCase;
import com.peergrab.domain.dispute.model.DisputeEvidence;
import com.peergrab.domain.errand.model.Errand;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 争议相关 JSON 视图。统一在这里拼字段，避免三个 controller（用户/仲裁/管理员）
 * 各写一套导致字段名漂移。
 *
 * <p>所有 long 型 ID 统一用字符串输出：前端 JS 只有 53 位安全整数，而雪花 ID 约 2.15e17，
 * 直接输出 number 会被 JSON.parse 截断（项目的 JacksonConfig 已全局把 long 序列化为字符串，
 * 这里显式转字符串只是让“金额”和“ID”在契约里一眼可区分）。</p>
 */
final class DisputeViewMapper {

    private DisputeViewMapper() {
    }

    static Map<String, Object> fullView(DisputeView view) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("dispute", disputeView(view.dispute()));
        data.put("errand", errandBrief(view.errand()));
        data.put("evidence", view.evidence().stream().map(DisputeViewMapper::evidenceView).toList());
        data.put("arbitration", view.arbitration() == null
                ? null : arbitrationView(view.arbitration()));
        data.putAll(flatView(view.dispute(), view.errand(), view.arbitration(), view.evidence()));
        return data;
    }

    static Map<String, Object> summaryView(DisputeSummary summary) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("dispute", disputeView(summary.dispute()));
        data.put("errand", errandBrief(summary.errand()));
        return data;
    }

    static Map<String, Object> listView(String status, List<DisputeSummary> items) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items.stream().map(DisputeViewMapper::summaryView).toList());
        data.put("status", status == null ? "ALL" : status);
        data.put("nextCursor", "");
        return data;
    }

    /** 前端 Phase 9 的扁平 Dispute 结构：保留嵌套视图给管理台，扁平字段给交易双方。 */
    static Map<String, Object> flatView(DisputeCase dispute, Errand errand,
                                        ArbitrationRecord arbitration) {
        return flatView(dispute, errand, arbitration, List.of());
    }

    static Map<String, Object> flatView(DisputeCase dispute, Errand errand,
                                        ArbitrationRecord arbitration, List<DisputeEvidence> evidence) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", String.valueOf(dispute.id()));
        view.put("errandId", String.valueOf(dispute.errandId()));
        view.put("errandTitle", errand == null ? null : errand.title());
        view.put("openedBy", String.valueOf(dispute.openedBy()));
        view.put("reason", dispute.reason());
        view.put("createdAt", dispute.createdAt() == null ? null : dispute.createdAt().toString());
        String status = dispute.status().name();
        view.put("status", "RESOLVED".equals(status) ? "DECIDED"
                : ("ARBITRATING".equals(status) ? "OPEN" : status));
        view.put("evidence", evidence == null ? List.of() : evidence.stream().map(DisputeViewMapper::evidenceView).toList());
        view.put("favor", arbitration == null ? null : arbitration.favor().name());
        view.put("runnerAmountCents", arbitration == null ? null : arbitration.runnerGrossCents());
        view.put("reasonOfDecision", arbitration == null ? null : arbitration.reason());
        view.put("decidedAt", arbitration == null || arbitration.createdAt() == null
                ? null : arbitration.createdAt().toString());
        return view;
    }

    static Map<String, Object> flatView(DisputeSummary summary) {
        return flatView(summary.dispute(), summary.errand(), null);
    }

    static Map<String, Object> disputeView(DisputeCase dispute) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", String.valueOf(dispute.id()));
        view.put("errandId", String.valueOf(dispute.errandId()));
        view.put("campusId", String.valueOf(dispute.campusId()));
        view.put("openedBy", String.valueOf(dispute.openedBy()));
        view.put("reason", dispute.reason());
        view.put("status", dispute.status().name());
        view.put("createdAt", dispute.createdAt() == null ? null : dispute.createdAt().toString());
        view.put("updatedAt", dispute.updatedAt() == null ? null : dispute.updatedAt().toString());
        return view;
    }

    static Map<String, Object> errandBrief(Errand errand) {
        if (errand == null) {
            return null;
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", String.valueOf(errand.id()));
        view.put("campusId", String.valueOf(errand.campusId()));
        view.put("publisherId", String.valueOf(errand.publisherId()));
        view.put("grabberId", errand.grabberId() == null ? null : String.valueOf(errand.grabberId()));
        view.put("title", errand.title());
        view.put("status", errand.status().name());
        view.put("rewardCents", errand.reward().cents());
        return view;
    }

    static Map<String, Object> evidenceView(DisputeEvidence evidence) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", String.valueOf(evidence.id()));
        view.put("disputeId", String.valueOf(evidence.disputeId()));
        view.put("uploaderId", String.valueOf(evidence.uploaderId()));
        view.put("side", evidence.side().name());
        view.put("fileId", evidence.fileId() == null ? null : String.valueOf(evidence.fileId()));
        view.put("content", evidence.content());
        view.put("description", evidence.content());
        view.put("fileUrl", evidence.fileId() == null ? null : "/api/files/" + evidence.fileId());
        view.put("fileName", null);
        view.put("createdAt", evidence.createdAt() == null ? null : evidence.createdAt().toString());
        return view;
    }

    static Map<String, Object> arbitrationView(ArbitrationRecord record) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", String.valueOf(record.id()));
        view.put("disputeId", String.valueOf(record.disputeId()));
        view.put("errandId", String.valueOf(record.errandId()));
        view.put("arbitratorId", String.valueOf(record.arbitratorId()));
        view.put("favor", record.favor().name());
        view.put("runnerGrossCents", record.runnerGrossCents());
        view.put("runnerNetCents", record.runnerNetCents());
        view.put("commissionCents", record.commissionCents());
        view.put("publisherRefundCents", record.publisherRefundCents());
        view.put("reason", record.reason());
        view.put("bizNo", record.bizNo());
        view.put("createdAt", record.createdAt() == null ? null : record.createdAt().toString());
        return view;
    }
}
