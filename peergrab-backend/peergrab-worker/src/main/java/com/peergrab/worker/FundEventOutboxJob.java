package com.peergrab.worker;

import com.peergrab.core.repository.wallet.JdbcFundEventOutboxRepository;
import com.peergrab.core.integration.tracing.TraceMessaging;
import com.peergrab.shared.MessagePayloadCodec;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.message.MessageBuilder;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/** MQ 不可用时只积压 outbox；恢复后继续投递，资金操作本身不等待 MQ。 */
@Component
@WorkerRole("delivery")
@ConditionalOnProperty(name = "peergrab.mq.enabled", havingValue = "true")
public class FundEventOutboxJob {

    private static final Logger log = LoggerFactory.getLogger(FundEventOutboxJob.class);
    private static final int BATCH_LIMIT = 100;

    private final JdbcFundEventOutboxRepository outbox;
    private final ClientServiceProvider provider;
    private final Producer producer;
    private final String topic;
    private final long maxRunNanos;
    private final int maxRetry;
    private final LongSupplier nanoTime;

    /** 可选注入：tracing 关闭或单测直接构造时为 null。 */
    private TraceMessaging traceMessaging;

    @Autowired(required = false)
    public void setTraceMessaging(TraceMessaging traceMessaging) {
        this.traceMessaging = traceMessaging;
    }

    /** 测试便捷构造（默认 10 秒预算）。 */
    public FundEventOutboxJob(JdbcFundEventOutboxRepository outbox,
                              ClientServiceProvider provider,
                              Producer producer,
                              String topic) {
        this(outbox, provider, producer, topic, 10_000L, 50);
    }

    @Autowired
    public FundEventOutboxJob(JdbcFundEventOutboxRepository outbox,
                              ClientServiceProvider provider,
                              Producer producer,
                              @Value("${peergrab.mq.topic.fund-event:errand-fund-event-v2}") String topic,
                              @Value("${peergrab.fund-outbox.max-run-ms:10000}") long maxRunMs,
                              @Value("${peergrab.fund-outbox.max-retry:50}") int maxRetry) {
        this(outbox, provider, producer, topic, maxRunMs, maxRetry, System::nanoTime);
    }

    FundEventOutboxJob(JdbcFundEventOutboxRepository outbox,
                       ClientServiceProvider provider, Producer producer,
                       String topic, long maxRunMs, LongSupplier nanoTime) {
        this(outbox, provider, producer, topic, maxRunMs, 50, nanoTime);
    }

    FundEventOutboxJob(JdbcFundEventOutboxRepository outbox,
                       ClientServiceProvider provider, Producer producer,
                       String topic, long maxRunMs, int maxRetry, LongSupplier nanoTime) {
        this.outbox = outbox;
        this.provider = provider;
        this.producer = producer;
        this.topic = topic;
        this.maxRunNanos = Math.max(1, maxRunMs) * 1_000_000L;
        this.maxRetry = Math.max(1, maxRetry);
        this.nanoTime = nanoTime;
    }

    @Scheduled(fixedDelayString = "${peergrab.fund-outbox.retry-interval-ms:2000}", scheduler = "mqSendScheduler")
    public void dispatch() {
        List<JdbcFundEventOutboxRepository.ClaimedEvent> pending = outbox.claimPending(BATCH_LIMIT);
        long started = nanoTime.getAsLong();
        int processed = 0;
        try {
            for (var claim : pending) {
                if (nanoTime.getAsLong() - started >= maxRunNanos) {
                    log.warn("资金事件投递达到单轮时间预算，剩余 {} 条留待下一轮",
                            pending.size() - processed);
                    break;
                }
                processed++;
                var event = claim.event();
                // 定时任务本身没有上游 span：为“投递”建 PRODUCER 根 span，消费者才能串到同一条链。
                Span span = traceMessaging == null
                        ? null : traceMessaging.startProducerSpan("fund-event.publish", topic);
                Tracer.SpanInScope scope = traceMessaging == null ? null : traceMessaging.withSpan(span);
                try {
                    MessageBuilder builder = provider.newMessageBuilder()
                            .setTopic(topic)
                            .setKeys(event.bizNo())
                            .setTag(event.type())
                            .setBody(payload(event).getBytes(StandardCharsets.UTF_8));
                    injectTraceHeaders(builder);
                    producer.send(builder.build());
                    if (!outbox.markClaimedSent(event.bizNo(), claim.claimToken())) {
                        log.warn("资金事件发送成功但领取已失效，可能重复投递 bizNo={}", event.bizNo());
                    }
                } catch (Exception e) {
                    try {
                        outbox.markClaimedRetry(event.bizNo(), claim.claimToken(), maxRetry, e.toString());
                    } catch (RuntimeException dbError) {
                        e.addSuppressed(dbError);
                    }
                    log.warn("资金事件投递失败，将重试 bizNo={} retry={}", event.bizNo(), event.retryCount(), e);
                } finally {
                    if (scope != null) {
                        try {
                            scope.close();
                        } catch (RuntimeException ignored) {
                            // 关闭 scope 失败不影响业务；span 仍会在下面结束。
                        }
                    }
                    if (traceMessaging != null) {
                        traceMessaging.endSpan(span);
                    }
                }
            }
        } finally {
            releaseUnprocessedClaims(pending, processed);
        }
    }

    /** 预算提前结束/异常退出时释放未处理事件的租约，避免空占 120 秒。 */
    private void releaseUnprocessedClaims(List<JdbcFundEventOutboxRepository.ClaimedEvent> pending,
                                          int processed) {
        for (int index = processed; index < pending.size(); index++) {
            var claim = pending.get(index);
            try {
                outbox.releaseClaim(claim.event().bizNo(), claim.claimToken());
            } catch (RuntimeException releaseFailure) {
                log.warn("释放未处理资金事件租约失败 bizNo={}", claim.event().bizNo(), releaseFailure);
            }
        }
    }

    static String payload(JdbcFundEventOutboxRepository.PendingEvent event) {
        return MessagePayloadCodec.fundEvent(event.bizNo(), event.type(), event.errandId(),
                event.publisherId(), event.runnerId(), event.amountCents(), event.commissionCents());
    }

    /** 把当前 span 的传播头放进 MQ properties；tracing 关闭时为空 Map，不改变消息形态。 */
    private void injectTraceHeaders(MessageBuilder builder) {
        if (traceMessaging == null) {
            return;
        }
        for (Map.Entry<String, String> header : traceMessaging.currentHeaders().entrySet()) {
            builder.addProperty(header.getKey(), header.getValue());
        }
    }
}
