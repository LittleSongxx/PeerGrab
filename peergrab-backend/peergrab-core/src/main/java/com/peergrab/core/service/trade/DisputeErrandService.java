package com.peergrab.core.service.trade;

import com.peergrab.core.model.dispute.DisputeCase;
import com.peergrab.core.repository.dispute.DisputeRepository;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    private final CacheEvictSupport cacheEvict;
    private final ErrandRepository errandRepository;
    private final RealtimeNotifier notifier;
    private final DisputeRepository disputeRepository;
    private final SnowflakeIdGenerator idGenerator;

    @Autowired
    public DisputeErrandService(ErrandRepository errandRepository,
                                CacheEvictSupport cacheEvict,
                                RealtimeNotifier notifier,
                                DisputeRepository disputeRepository,
                                SnowflakeIdGenerator idGenerator) {
        this.errandRepository = errandRepository;
        this.cacheEvict = cacheEvict;
        this.notifier = notifier;
        this.disputeRepository = disputeRepository;
        this.idGenerator = idGenerator;
    }

    /**
     * @deprecated 仅兼容不装配争议模块的旧单元测试；生产请用五参构造。
     */
    @Deprecated
    public DisputeErrandService(ErrandRepository errandRepository,
                                CacheEvictSupport cacheEvict,
                                RealtimeNotifier notifier) {
        this(errandRepository, cacheEvict, notifier, null, null);
    }

    /** 兼容旧调用：原因留空，由服务端生成可读默认值。 */
    @Transactional(rollbackFor = Exception.class)
    public void raise(long errandId, long operatorId) {
        raise(errandId, operatorId, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public void raise(long errandId, long operatorId, String reason) {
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
        // 状态变了，详情缓存必须失效。挂在事务提交后执行（见 CacheEvictSupport 的注释）
        cacheEvict.evictAfterCommit(errandId);
        AfterCommitRealtime.send(() -> notifier.errandStatusChanged(
                errand.id(), errand.publisherId(), errand.grabberId(),
                ErrandStatus.DISPUTED.name(), errand.round()));
    }

    private void createDisputeCase(Errand errand, long operatorId, String reason) {
        if (disputeRepository == null || idGenerator == null) {
            return;
        }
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
