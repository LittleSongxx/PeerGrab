package com.peergrab.application.usecase.identity;

import com.peergrab.domain.dispute.ports.DisputeRepository;
import com.peergrab.domain.errand.model.Errand;
import com.peergrab.domain.errand.ports.ErrandRepository;
import com.peergrab.domain.identity.model.Role;
import com.peergrab.domain.identity.model.StoredFile;
import com.peergrab.domain.identity.ports.FileStoragePort;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.Set;

/**
 * 文件用例：上传 + 受控下载。
 *
 * <p>下载授权分三层：
 * <ol>
 *   <li>owner 本人；</li>
 *   <li>ADMIN / ARBITRATOR（仲裁员需要查看争议证据）；</li>
 *   <li>争议证据的“对方当事人”：文件 purpose=DISPUTE_EVIDENCE 且被 dispute_evidence
 *       引用时，该任务的发单人或当前跑腿均可读——否则双方无法看到对方提交的证据。</li>
 * </ol>
 * 第 3 层只对争议证据开放，不改变学生证等文件的“仅 owner/管理员”最小权限。
 */
@Service
public class FileUseCase {

    private final FileStoragePort storage;
    private final DisputeRepository disputeRepository;
    private final ErrandRepository errandRepository;

    @Autowired
    public FileUseCase(FileStoragePort storage,
                       DisputeRepository disputeRepository,
                       ErrandRepository errandRepository) {
        this.storage = storage;
        this.disputeRepository = disputeRepository;
        this.errandRepository = errandRepository;
    }

    /**
     * @deprecated 仅兼容不装配争议模块的旧单元测试；生产请用三参构造。
     */
    @Deprecated
    public FileUseCase(FileStoragePort storage) {
        this(storage, null, null);
    }

    public record Loaded(StoredFile file, byte[] bytes) {
    }

    public StoredFile store(long ownerId, String purposeWire, String originalName,
                            String contentType, byte[] content) {
        StoredFile.Purpose purpose = StoredFile.Purpose.fromWire(purposeWire)
                .orElseThrow(() -> new BizException(ErrorCode.INVALID_ARGUMENT,
                        "purpose=" + purposeWire));
        return storage.store(ownerId, purpose, originalName, contentType, content);
    }

    public Loaded load(long requesterId, Set<Role> roles, long fileId) {
        StoredFile file = storage.findMetadata(fileId)
                .orElseThrow(() -> new BizException(ErrorCode.FILE_NOT_FOUND, "id=" + fileId));
        Set<Role> safeRoles = roles == null ? Set.of() : roles;
        boolean allowed = file.ownedBy(requesterId)
                || safeRoles.contains(Role.ADMIN)
                || safeRoles.contains(Role.ARBITRATOR)
                || isDisputeEvidenceParty(file, requesterId);
        if (!allowed) {
            throw new BizException(ErrorCode.ROLE_NOT_ALLOWED, "无权访问该文件");
        }
        return new Loaded(file, storage.read(file));
    }

    /** 争议证据的对方当事人授权：文件被证据引用，且 requester 是该任务双方之一。 */
    private boolean isDisputeEvidenceParty(StoredFile file, long requesterId) {
        if (file.purpose() != StoredFile.Purpose.DISPUTE_EVIDENCE
                || disputeRepository == null || errandRepository == null) {
            return false;
        }
        Optional<Long> errandId = disputeRepository.findEvidenceErrandIdByFileId(file.id());
        if (errandId.isEmpty()) {
            return false;
        }
        Optional<Errand> errand = errandRepository.findById(errandId.get());
        if (errand.isEmpty()) {
            return false;
        }
        Errand value = errand.get();
        return value.publisherId() == requesterId
                || (value.grabberId() != null && value.grabberId() == requesterId);
    }
}
