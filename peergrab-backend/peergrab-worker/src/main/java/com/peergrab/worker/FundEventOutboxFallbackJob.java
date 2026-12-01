package com.peergrab.worker;

import com.peergrab.core.repository.wallet.JdbcFundEventOutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * scan-only / MQ 关闭时的资金事件兜底消费者：从同库 outbox 直接落站内消息。
 *
 * <p>生产默认走 MQ（FundEventOutboxJob + FundEventConsumer）；该 job 只在
 * {@code peergrab.mq.enabled=false} 时装配，避免与 MQ 投递并发抢同一批事件。
 * 通知表唯一键保证幂等。</p>
 */
@Component
@WorkerRole("delivery")
@ConditionalOnProperty(name = "peergrab.mq.enabled", havingValue = "false")
public class FundEventOutboxFallbackJob {

    private static final Logger log = LoggerFactory.getLogger(FundEventOutboxFallbackJob.class);
    private static final int BATCH_LIMIT = 100;

    private final JdbcFundEventOutboxRepository outbox;
    private final FundEventNotificationHandler notificationHandler;
    private final int maxRetry;

    public FundEventOutboxFallbackJob(JdbcFundEventOutboxRepository outbox,
                                      FundEventNotificationHandler notificationHandler,
                                      @Value("${peergrab.fund-outbox.max-retry:50}") int maxRetry) {
        this.outbox = outbox;
        this.notificationHandler = notificationHandler;
        this.maxRetry = Math.max(1, maxRetry);
    }

    @Scheduled(fixedDelayString = "${peergrab.fund-outbox.retry-interval-ms:2000}",
            scheduler = "fastTaskScheduler")
    public void dispatch() {
        List<JdbcFundEventOutboxRepository.ClaimedEvent> claims = outbox.claimPending(BATCH_LIMIT);
        for (var claim : claims) {
            var event = claim.event();
            try {
                notificationHandler.onEvent(event.bizNo(), event.type(), event.errandId(),
                        event.publisherId(), event.runnerId(), event.amountCents(),
                        event.commissionCents());
                if (!outbox.markClaimedSent(event.bizNo(), claim.claimToken())) {
                    log.warn("资金事件兜底消费成功但领取已失效 bizNo={}", event.bizNo());
                }
            } catch (RuntimeException e) {
                try {
                    outbox.markClaimedRetry(event.bizNo(), claim.claimToken(), maxRetry, e.toString());
                } catch (RuntimeException dbError) {
                    e.addSuppressed(dbError);
                }
                log.warn("资金事件兜底消费失败，将重试 bizNo={} retry={}", event.bizNo(), event.retryCount(), e);
            }
        }
    }
}
