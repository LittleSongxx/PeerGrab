package com.peergrab.core.service.trade;

import com.peergrab.core.model.dispute.DisputeCase;
import com.peergrab.core.repository.dispute.DisputeRepository;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * 发起争议用例：ACCEPTED / PICKED_UP / DELIVERED -> DISPUTED。
 *
 * 发单人与当前跑腿都能发起。托管资金在 DISPUTED 状态下既不结算也不退款，
 * 原地冻住等仲裁——这是资金的安全阀，避免"钱已给跑腿但发单人说没收到"的死局。
 * 所以本用例不碰任何资金，只改状态，并在同一个事务里登记 dispute_case（如果尚未登记）。
 *
 * <p>dispute_case 与 errand 状态同事务：状态改了却没有争议单，会让仲裁工作台看不到；
 * 争议单存在而任务没进入 DISPUTED，则证据/裁决都无从挂载。唯一键 uk_dispute_errand
 * 让重复/历史数据不会产生第二条争议单。</p>
 */
@Service
public class DisputeErrandService {

    private static final Logger log = LoggerFactory.getLogger(DisputeErrandService.class);
    private static final int MAX_REASON_CHARS = 255;

    private final ErrandStatusUpdates updates;
    private final ErrandRepository errandRepository;
    private final DisputeRepository disputeRepository;
    private final SnowflakeIdGenerator idGenerator;

    public DisputeErrandService(ErrandRepository errandRepository,
                                ErrandStatusUpdates updates,
                                DisputeRepository disputeRepository,
                                SnowflakeIdGenerator idGenerator) {
        this.errandRepository = errandRepository;
        this.updates = updates;
        this.disputeRepository = disputeRepository;
        this.idGenerator = idGenerator;
    }

    /** 兼容旧调用：原因留空，由服务端生成可读默认值。 */
    public void raise(long errandId, long operatorId) {
        raise(errandId, operatorId, null);
    }

    public void raise(long errandId, long operatorId, String reason) {
        updates.apply(() -> raiseInTransaction(errandId, operatorId, reason));
    }

    private Errand raiseInTransaction(long errandId, long operatorId, String reason) {
        Errand errand = errandRepository.findById(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + errandId));
        ErrandStatus from = errand.status();
        long versionBefore = errand.version();

        // 业务模型校验"必须是当事双方之一"
        errand.raiseDispute(operatorId, versionBefore);

        int updated = errandRepository.casDispute(errandId, versionBefore);
        if (updated == 0) {
            throw new BizException(ErrorCode.STALE_VERSION, "发起争议失败，状态已变更 errandId=" + errandId);
        }
        errandRepository.appendStatusLog(errandId, from, ErrandStatus.DISPUTED, errand.round(), operatorId);
        createDisputeCase(errand, operatorId, reason);
        return errand;
    }

    private void createDisputeCase(Errand errand, long operatorId, String reason) {
        String detail = normalizeReason(reason, operatorId);
        Instant now = Instant.now();
        boolean inserted = disputeRepository.insertCase(new DisputeCase(
                idGenerator.nextId(), errand.id(), errand.campusId(), operatorId,
                detail, DisputeCase.Status.OPEN, now, now));
        if (!inserted) {
            log.info("争议单已存在，跳过重复登记 errandId={}", errand.id());
        }
    }

    private static String normalizeReason(String reason, long operatorId) {
        String trimmed = reason == null ? "" : reason.strip();
        if (trimmed.isEmpty()) {
            trimmed = "用户 " + operatorId + " 发起争议（未填写原因）";
        }
        return trimmed.length() <= MAX_REASON_CHARS
                ? trimmed : trimmed.substring(0, MAX_REASON_CHARS);
    }
}
