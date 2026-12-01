package com.peergrab.core.service.trade;

import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.core.model.errand.Errand;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.function.Consumer;
import java.util.function.Supplier;

/** Update derived views after the status transaction commits and returns its connection. */
@Component
public class ErrandStatusUpdates {
    private static final Logger log = LoggerFactory.getLogger(ErrandStatusUpdates.class);
    private final TradeTransactions transactions;
    private final CacheEvictSupport cache;
    private final RealtimeNotifier notifier;

    public ErrandStatusUpdates(TradeTransactions transactions, CacheEvictSupport cache, RealtimeNotifier notifier) {
        this.transactions = transactions;
        this.cache = cache;
        this.notifier = notifier;
    }

    void apply(Supplier<Errand> write) {
        apply(write, ignored -> {});
    }

    void apply(Supplier<Errand> write, Consumer<Errand> cleanup) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("状态更新必须拥有独立事务边界");
        }
        Errand changed = WalletDeadlockRetry.execute(
                () -> transactions.status(status -> write.get()));
        if (changed == null) return;
        try {
            cleanup.accept(changed);
        } catch (RuntimeException failure) {
            log.warn("状态已提交，候选清理失败 errandId={}", changed.id(), failure);
        }
        try {
            cache.evictAfterCommit(changed.id());
        } catch (RuntimeException failure) {
            log.warn("状态已提交，缓存刷新失败 errandId={}", changed.id(), failure);
        }
        try {
            notifier.errandStatusChanged(changed.id(), changed.publisherId(), changed.grabberId(),
                    changed.status().name(), changed.round());
        } catch (RuntimeException failure) {
            log.warn("状态已提交，实时通知失败 errandId={}", changed.id(), failure);
        }
    }
}
