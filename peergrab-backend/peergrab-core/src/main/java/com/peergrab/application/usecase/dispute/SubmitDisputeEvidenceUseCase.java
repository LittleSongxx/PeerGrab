package com.peergrab.application.usecase.dispute;

import com.peergrab.domain.dispute.model.DisputeCase;
import com.peergrab.domain.dispute.model.DisputeEvidence;
import com.peergrab.domain.dispute.ports.DisputeRepository;
import com.peergrab.domain.errand.model.Errand;
import com.peergrab.domain.errand.ports.ErrandRepository;
import com.peergrab.domain.identity.model.StoredFile;
import com.peergrab.domain.identity.ports.FileStoragePort;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * 争议证据提交：交易双方（发单人/当前跑腿）各自提交文本或文件证据。
 *
 * <p>三个约束：
 * <ul>
 *   <li>只有交易双方能提交——提交者身份来自 token，side 由身份推导，不接受客户端传；</li>
 *   <li>文件必须是提交者自己的 DISPUTE_EVIDENCE 文件——防止引用他人文件或学生证；</li>
 *   <li>已 RESOLVED 的争议不再接收证据（DISPUTE_NOT_OPEN）。</li>
 * </ul>
 *
 * <p>首次证据提交把争议从 OPEN 推进到 ARBITRATING（状态 CAS，重复提交不失败）。</p>
 */
@Service
public class SubmitDisputeEvidenceUseCase {

    private static final int MAX_CONTENT_CHARS = 2000;

    private final ErrandRepository errandRepository;
    private final DisputeRepository disputeRepository;
    private final FileStoragePort fileStorage;
    private final SnowflakeIdGenerator idGenerator;

    public SubmitDisputeEvidenceUseCase(ErrandRepository errandRepository,
                                        DisputeRepository disputeRepository,
                                        FileStoragePort fileStorage,
                                        SnowflakeIdGenerator idGenerator) {
        this.errandRepository = errandRepository;
        this.disputeRepository = disputeRepository;
        this.fileStorage = fileStorage;
        this.idGenerator = idGenerator;
    }

    @Transactional(rollbackFor = Exception.class)
    public DisputeEvidence submit(long errandId, long uploaderId, Long fileId, String content) {
        Errand errand = errandRepository.findById(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + errandId));
        DisputeCase dispute = disputeRepository.findByErrandId(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.DISPUTE_NOT_FOUND,
                        "errandId=" + errandId));
        if (dispute.status().resolved()) {
            throw new BizException(ErrorCode.DISPUTE_NOT_OPEN, "争议已裁决 disputeId=" + dispute.id());
        }
        DisputeEvidence.Side side = sideOf(errand, uploaderId);
        String normalized = normalizeContent(content);
        if (fileId == null && normalized == null) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "fileId 与 content 至少提供一个");
        }
        if (fileId != null) {
            requireOwnDisputeFile(fileId, uploaderId);
        }
        DisputeEvidence evidence = new DisputeEvidence(idGenerator.nextId(), dispute.id(),
                uploaderId, side, fileId, normalized, Instant.now());
        disputeRepository.insertEvidence(evidence);
        // 有证据即表示进入仲裁处理中；并发提交时只有一次 CAS 成功，失败不报错。
        disputeRepository.updateStatus(dispute.id(),
                DisputeCase.Status.OPEN, DisputeCase.Status.ARBITRATING);
        return evidence;
    }

    private DisputeEvidence.Side sideOf(Errand errand, long uploaderId) {
        if (errand.publisherId() == uploaderId) {
            return DisputeEvidence.Side.PUBLISHER;
        }
        if (errand.grabberId() != null && errand.grabberId() == uploaderId) {
            return DisputeEvidence.Side.RUNNER;
        }
        throw new BizException(ErrorCode.EVIDENCE_NOT_ALLOWED,
                "只有该任务的发单人或当前跑腿能提交证据 userId=" + uploaderId);
    }

    private void requireOwnDisputeFile(long fileId, long uploaderId) {
        StoredFile file = fileStorage.findMetadata(fileId)
                .orElseThrow(() -> new BizException(ErrorCode.FILE_NOT_FOUND, "id=" + fileId));
        if (file.purpose() != StoredFile.Purpose.DISPUTE_EVIDENCE || !file.ownedBy(uploaderId)) {
            throw new BizException(ErrorCode.EVIDENCE_NOT_ALLOWED,
                    "只能引用本人上传的 DISPUTE_EVIDENCE 文件 fileId=" + fileId);
        }
    }

    private static String normalizeContent(String content) {
        if (content == null) {
            return null;
        }
        String trimmed = content.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_CONTENT_CHARS) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT,
                    "证据说明最多 " + MAX_CONTENT_CHARS + " 字");
        }
        return trimmed;
    }
}
