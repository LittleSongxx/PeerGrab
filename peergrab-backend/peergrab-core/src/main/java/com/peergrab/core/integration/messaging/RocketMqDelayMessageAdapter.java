package com.peergrab.core.integration.messaging;

import com.peergrab.core.integration.messaging.DelayMessageSender;

import com.peergrab.core.integration.tracing.TraceMessaging;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.message.MessageBuilder;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 延迟消息端口的 RocketMQ 实现。
 *
 * 用 5.x 的 setDeliveryTimestamp 做任意时间定时消息——这是选 5.x 客户端的唯一理由。
 * 4.x 的 remoting 客户端只有 18 个固定 delay level（1s/5s/10s/30s/1m/2m...），
 * 满足不了"5 分钟后精确投递"，更别提业务上可能要的任意时长。
 *
 * 注意 topic 必须是 DELAY 类型，否则 broker 会拒绝定时消息：
 *   mqadmin updateTopic -t errand-confirm-timeout -a +message.type=DELAY
 * 这一步在 docker/init-mq.sh 里做。
 */
@Component
@ConditionalOnProperty(name = "peergrab.mq.enabled", havingValue = "true")
public class RocketMqDelayMessageAdapter implements DelayMessageSender {

    private static final Logger log = LoggerFactory.getLogger(RocketMqDelayMessageAdapter.class);

    private final ClientServiceProvider provider;
    private final Producer producer;
    private final long failureCooldownMillis;
    private final LongSupplier clock;
    private final AtomicLong unavailableUntil = new AtomicLong();

    /** 可选注入：tracing 关闭或单测直接构造时为 null，发送路径保持原语义。 */
    private TraceMessaging traceMessaging;

    @Autowired(required = false)
    public void setTraceMessaging(TraceMessaging traceMessaging) {
        this.traceMessaging = traceMessaging;
    }

    /** 便捷构造：默认 5s 故障冷却窗口。 */
    public RocketMqDelayMessageAdapter(ClientServiceProvider provider, Producer producer) {
        this(provider, producer, 5_000L, System::currentTimeMillis);
    }

    @Autowired
    public RocketMqDelayMessageAdapter(ClientServiceProvider provider, Producer producer,
                                       @Value("${peergrab.mq.failure-cooldown-ms:5000}") long failureCooldownMs) {
        this(provider, producer, failureCooldownMs, System::currentTimeMillis);
    }

    /** 测试用时钟注入构造。 */
    RocketMqDelayMessageAdapter(ClientServiceProvider provider, Producer producer,
                                long failureCooldownMs, LongSupplier clock) {
        this.provider = provider;
        this.producer = producer;
        this.failureCooldownMillis = Math.max(0, failureCooldownMs);
        this.clock = clock;
    }

    /**
     * Broker 故障后短期拒发：worker 的重发任务据此快速返回，
     * 不再一条条等满请求超时，把调度线程让给兜底扫描。
     */
    @Override
    public boolean available() {
        return clock.getAsLong() >= unavailableUntil.get();
    }

    @Override
    public void send(String topic, String msgKey, String payload, Instant deliverAt) {
        try {
            var builder = provider.newMessageBuilder()
                    .setTopic(topic)
                    // msgKey 既是业务幂等键，也让消息在控制台可按 key 检索，排障方便
                    .setKeys(msgKey)
                    .setBody(payload.getBytes(StandardCharsets.UTF_8));
            injectTraceHeaders(builder);
            // DELAY topic 必须始终发送 DELAY 类型。重试已过期的消息时用最短延迟，
            // 避免过去的时间戳被 broker 拒绝，也避免改成 NORMAL 类型被 topic 拒绝。
            builder.setDeliveryTimestamp(Math.max(deliverAt.toEpochMilli(),
                    Instant.now().plusSeconds(2).toEpochMilli()));
            Message message = builder.build();
            var receipt = producer.send(message);
            log.debug("定时消息已投递 msgKey={} msgId={} deliverAt={}", msgKey, receipt.getMessageId(), deliverAt);
        } catch (Exception e) {
            // 抛 RuntimeException 让上层感知：消息仍是 PENDING，worker 会重发；
            // 同时进入冷却窗口，避免重发任务连续等待请求超时。
            if (failureCooldownMillis > 0) {
                unavailableUntil.set(clock.getAsLong() + failureCooldownMillis);
            }
            throw new IllegalStateException("定时消息发送失败 msgKey=" + msgKey, e);
        }
    }

    /**
     * 把当前 span 的传播头放进 MQ properties（B3/W3C 由 Propagator 决定）。
     * tracing 关闭时 currentHeaders() 为空 Map，不改变消息形态。
     */
    private void injectTraceHeaders(MessageBuilder builder) {
        if (traceMessaging == null) {
            return;
        }
        for (Map.Entry<String, String> header : traceMessaging.currentHeaders().entrySet()) {
            builder.addProperty(header.getKey(), header.getValue());
        }
    }
}
