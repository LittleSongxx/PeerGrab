package com.peergrab.core.service.trade;

import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.model.grab.GrabRequest;
import com.peergrab.core.repository.grab.GrabRequestRepository;
import com.peergrab.core.integration.grab.GrabSlotStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 抢单请求的恢复用例：以数据库为入口收敛 PROCESSING 请求，不依赖扫 Redis key。
 *
 * <p>两类恢复：
 * <ol>
 *   <li>业务已提交但请求行未终结（进程在提交后、响应前崩溃）→ 收敛为 SUCCEEDED 并补跑副作用；</li>
 *   <li>业务未提交且租约已过期 → 收敛为 EXPIRED；若任务仍在 PUBLISHED 且无名额占用，
 *       丢弃可能残留的 Redis 预占快照，让下一次请求走数据库 CAS 兜底。</li>
 * </ol>
 * 绝不在"查不到 grab_record"时臆断成功，也不在没有数据库事实时直接恢复名额。</p>
 */
@Service
public class GrabRequestRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(GrabRequestRecoveryService.class);

    private final GrabRequestRepository requests;
    private final GrabRequestStep step;
    private final GrabCommitSideEffects sideEffects;
    private final ErrandRepository errands;
    private final GrabSlotStore grabSlotStore;
    private final Counter recoveredCounter;
    private final Counter expiredCounter;
    private final Counter failedCounter;

    public GrabRequestRecoveryService(GrabRequestRepository requests,
                                      GrabRequestStep step,
                                      GrabCommitSideEffects sideEffects,
                                      ErrandRepository errands,
                                      GrabSlotStore grabSlotStore,
                                      MeterRegistry registry) {
        this.requests = requests;
        this.step = step;
        this.sideEffects = sideEffects;
        this.errands = errands;
        this.grabSlotStore = grabSlotStore;
        this.recoveredCounter = registry.counter("peergrab.grab-request.recovery", "outcome", "recovered");
        this.expiredCounter = registry.counter("peergrab.grab-request.recovery", "outcome", "expired");
        this.failedCounter = registry.counter("peergrab.grab-request.recovery", "outcome", "failed");
    }

    /** @return 本轮收敛的请求数（成功恢复 + 过期回收） */
    public int expireBatch(int limit) {
        int recovered = 0;
        int expired = 0;
        for (GrabRequest stale : requests.findExpired(limit)) {
            try {
                GrabRequestStep.ReconcileResult result = step.reconcile(stale);
                if (result.recoveredSuccess()) {
                    sideEffects.run(result.request().errandId());
                    recoveredCounter.increment();
                    recovered++;
                } else {
                    clearStaleRedisReservation(result.request());
                    expiredCounter.increment();
                    expired++;
                }
            } catch (RuntimeException e) {
                // 收敛失败下一轮继续扫；请求行仍是 PROCESSING，不会丢。
                failedCounter.increment();
                log.warn("抢单请求恢复失败 requestId={} errandId={}", stale.id(), stale.errandId(), e);
            }
        }
        if (recovered + expired > 0) {
            log.info("抢单请求恢复完成 恢复成功={} 过期回收={}", recovered, expired);
        }
        return recovered + expired;
    }

    /**
     * 只清"数据库明确说任务可抢、且没人占名额"时的陈旧 Redis 预占快照。
     * 若任务已被别人抢中/流转，交给线上链路正常处理，绝不盲目 INCR 名额。
     */
    private void clearStaleRedisReservation(GrabRequest request) {
        Errand errand = errands.findById(request.errandId()).orElse(null);
        if (errand == null || errand.status() != ErrandStatus.PUBLISHED
                || errand.grabberId() != null || errand.slotTaken() != 0) {
            return;
        }
        // 与 v1 的 healStaleRedisReservation 保持一致：别家请求可能刚建立 Redis 占位，
        // 此时整把 invalidate 会清掉它的预占；pending 窗口内交给下一次抢单路径自愈。
        if (grabSlotStore.reservationPending(request.errandId())) {
            log.debug("存在在途 Redis 预占，跳过陈旧快照清理 errandId={}", request.errandId());
            return;
        }
        try {
            grabSlotStore.invalidate(request.errandId());
        } catch (RuntimeException e) {
            log.warn("陈旧 Redis 预占快照清理失败 errandId={}", request.errandId(), e);
        }
    }
}
