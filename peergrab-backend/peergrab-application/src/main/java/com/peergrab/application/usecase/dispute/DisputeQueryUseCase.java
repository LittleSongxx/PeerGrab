package com.peergrab.application.usecase.dispute;

import com.peergrab.application.usecase.security.ActorRolePolicy;
import com.peergrab.domain.dispute.model.ArbitrationRecord;
import com.peergrab.domain.dispute.model.DisputeCase;
import com.peergrab.domain.dispute.model.DisputeEvidence;
import com.peergrab.domain.dispute.ports.DisputeRepository;
import com.peergrab.domain.errand.model.Errand;
import com.peergrab.domain.errand.ports.ErrandRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 争议只读查询：任务争议详情、仲裁工作台列表/详情。
 *
 * <p>可见性：交易双方、ARBITRATOR、ADMIN 可看单条争议；列表只对 ARBITRATOR/ADMIN 开放。
 * 争议单本身不返回给无关浏览器用户，避免把双方证据与资金裁决细节暴露给第三方。</p>
 */
@Service
public class DisputeQueryUseCase {

    private static final int MAX_LIMIT = 100;

    private final DisputeRepository disputeRepository;
    private final ErrandRepository errandRepository;
    private final ActorRolePolicy rolePolicy;

    public DisputeQueryUseCase(DisputeRepository disputeRepository,
                               ErrandRepository errandRepository,
                               ActorRolePolicy rolePolicy) {
        this.disputeRepository = disputeRepository;
        this.errandRepository = errandRepository;
        this.rolePolicy = rolePolicy;
    }

    /** 单条争议的完整视图（含证据与裁决记录，裁决记录可能为 null）。 */
    public record DisputeView(DisputeCase dispute, Errand errand,
                              List<DisputeEvidence> evidence, ArbitrationRecord arbitration) {
    }

    /** 工作台列表行：争议 + 任务摘要。 */
    public record DisputeSummary(DisputeCase dispute, Errand errand) {
    }

    public DisputeView byErrand(long errandId, long viewerId) {
        DisputeCase dispute = disputeRepository.findByErrandId(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.DISPUTE_NOT_FOUND,
                        "errandId=" + errandId));
        Errand errand = errandRepository.findById(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + errandId));
        requireVisible(errand, viewerId);
        return view(dispute, errand);
    }

    public DisputeView byDisputeId(long disputeId, long viewerId) {
        DisputeCase dispute = disputeRepository.findById(disputeId)
                .orElseThrow(() -> new BizException(ErrorCode.DISPUTE_NOT_FOUND,
                        "disputeId=" + disputeId));
        Errand errand = errandRepository.findById(dispute.errandId())
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND,
                        "id=" + dispute.errandId()));
        requireVisible(errand, viewerId);
        return view(dispute, errand);
    }

    public List<DisputeSummary> list(String statusWire, int limit, long viewerId) {
        requireWorker(viewerId);
        // 前端契约：OPEN=所有未裁决（OPEN + ARBITRATING），DECIDED=RESOLVED；
        // 后端原始状态 OPEN/ARBITRATING/RESOLVED/ALL 也继续支持。
        String wire = statusWire == null ? null : statusWire.trim();
        boolean activeOnly = "OPEN".equalsIgnoreCase(wire);
        if ("DECIDED".equalsIgnoreCase(wire)) {
            wire = "RESOLVED";
        }
        DisputeCase.Status status = activeOnly ? null : DisputeCase.Status.fromWire(wire);
        int safeLimit = Math.min(Math.max(1, limit), MAX_LIMIT);
        return disputeRepository.findRecent(status, safeLimit).stream()
                .filter(dispute -> !activeOnly || dispute.status() != DisputeCase.Status.RESOLVED)
                .map(dispute -> new DisputeSummary(dispute,
                        errandRepository.findById(dispute.errandId()).orElse(null)))
                .toList();
    }

    private DisputeView view(DisputeCase dispute, Errand errand) {
        return new DisputeView(dispute, errand,
                disputeRepository.findEvidenceByDispute(dispute.id()),
                disputeRepository.findArbitrationByDispute(dispute.id()).orElse(null));
    }

    private void requireVisible(Errand errand, long viewerId) {
        if (canView(errand, viewerId)) {
            return;
        }
        throw new BizException(ErrorCode.ROLE_NOT_ALLOWED, "无权查看该争议");
    }

    private boolean canView(Errand errand, long viewerId) {
        if (errand.publisherId() == viewerId) {
            return true;
        }
        if (errand.grabberId() != null && errand.grabberId() == viewerId) {
            return true;
        }
        return rolePolicy.isArbitrator(viewerId) || rolePolicy.isAdmin(viewerId);
    }

    private void requireWorker(long viewerId) {
        if (!rolePolicy.isArbitrator(viewerId) && !rolePolicy.isAdmin(viewerId)) {
            throw new BizException(ErrorCode.ROLE_NOT_ALLOWED, "只有仲裁员/管理员能查看争议列表");
        }
    }
}
