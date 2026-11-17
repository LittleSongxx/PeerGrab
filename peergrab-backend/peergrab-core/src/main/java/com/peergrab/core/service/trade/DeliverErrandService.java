package com.peergrab.core.service.trade;

import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.repository.errand.LocalMessageRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * 送达用例：PICKED_UP -> DELIVERED。
 * 同时通过本地消息表登记一条延迟消息，到期触发自动结算。
 *
 * 为什么用本地消息表而不是事务消息：
 * 自动结算需要"24 小时后投递"这个延迟，而事务消息不支持 setDeliveryTimestamp。
 * 需要"延迟 + 与事务一致"时，本地消息表是唯一选择。
 */
@Service
public class DeliverErrandService {

    private static final Logger log = LoggerFactory.getLogger(DeliverErrandService.class);

    private final ErrandRepository errandRepository;
    private final LocalMessageRepository localMessageRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final CacheEvictSupport cacheEvict;
    private final RealtimeNotifier notifier;
    private final String autoSettleTopic;

    public DeliverErrandService(ErrandRepository errandRepository,
                                LocalMessageRepository localMessageRepository,
                                SnowflakeIdGenerator idGenerator,
                                CacheEvictSupport cacheEvict,
                                RealtimeNotifier notifier,
                                @org.springframework.beans.factory.annotation.Value("${peergrab.mq.topic.auto-settle:errand-auto-settle}") String autoSettleTopic) {
        this.errandRepository = errandRepository;
        this.localMessageRepository = localMessageRepository;
        this.idGenerator = idGenerator;
        this.cacheEvict = cacheEvict;
        this.notifier = notifier;
        this.autoSettleTopic = autoSettleTopic;
    }

    @Transactional(rollbackFor = Exception.class)
    public void deliver(long errandId, long runnerId) {
        Errand errand = errandRepository.findById(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + errandId));
        if (errand.status() == ErrandStatus.DELIVERED
                && java.util.Objects.equals(errand.grabberId(), runnerId)) {
            // 弱网/双击重试：已送达且仍是当前跑腿，按幂等成功处理（自动结算消息也已登记）。
            return;
        }
        // 领域校验
        errand.deliver(runnerId, errand.version(), Instant.now());

        int updated = errandRepository.casDeliver(errandId, runnerId, errand.version() - 1);
        if (updated == 0) {
            throw new BizException(ErrorCode.STALE_VERSION, "deliver failed");
        }
        errandRepository.appendStatusLog(errandId, ErrandStatus.PICKED_UP, ErrandStatus.DELIVERED,
                errand.round(), runnerId);

        // 状态变了，详情缓存失效（事务提交后执行）
        cacheEvict.evictAfterCommit(errandId);

        // 登记 24h 自动结算的延迟消息（本地消息表保证"事务成功则消息必发"）
        String msgKey = DelayTaskPolicy.autoSettleKey(errandId);
        String payload = DelayTaskPolicy.autoSettlePayload(errandId);
        Instant deliverAt = errandRepository.findById(errandId)
                .map(Errand::autoSettleDeadlineAt)
                .orElseThrow(() -> new IllegalStateException("送达后未写入自动结算截止时间 errandId=" + errandId));
        boolean fresh = localMessageRepository.enqueue(
                idGenerator.nextId(), msgKey, autoSettleTopic, payload, deliverAt);
        if (fresh) {
            log.info("已登记自动结算延迟消息 errandId={} deliverAt={}", errandId, deliverAt);
        }
        AfterCommitRealtime.send(() -> notifier.errandStatusChanged(
                errand.id(), errand.publisherId(), errand.grabberId(),
                ErrandStatus.DELIVERED.name(), errand.round()));
    }
}
