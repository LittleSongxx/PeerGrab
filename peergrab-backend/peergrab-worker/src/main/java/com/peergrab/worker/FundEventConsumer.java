package com.peergrab.worker;

import com.peergrab.core.integration.tracing.TraceMessaging;
import com.peergrab.shared.MessagePayloadCodec;
import jakarta.annotation.PreDestroy;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.FilterExpressionType;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Collections;

/**
 * 资金事件消费者：结算/退款/仲裁完成后落站内消息。
 *
 * 消息来自同库 outbox，Worker 成功投递后标记 SENT；重复投递仍可能发生。
 * 消费端幂等靠 notification 表
 * uk_msg_user(msg_key, user_id) 唯一索引：MQ 是 at-least-once，
 * 重复消费时 insertIfAbsent 返回 false，照常 ACK。
 */
@Component
@WorkerRole("delivery")
@ConditionalOnProperty(name = "peergrab.mq.enabled", havingValue = "true")
public class FundEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(FundEventConsumer.class);

    private final ClientServiceProvider provider;
    private final ClientConfiguration configuration;
    private final FundEventNotificationHandler notificationHandler;
    private final String topic;
    private final String group;

    private PushConsumer consumer;

    /** 可选注入：tracing 关闭时为 no-op，幂等 ACK 语义完全不变。 */
    private TraceMessaging traceMessaging;

    @Autowired(required = false)
    public void setTraceMessaging(TraceMessaging traceMessaging) {
        this.traceMessaging = traceMessaging;
    }

    public FundEventConsumer(ClientServiceProvider provider,
                             ClientConfiguration configuration,
                             FundEventNotificationHandler notificationHandler,
                             @Value("${peergrab.mq.topic.fund-event:errand-fund-event-v2}") String topic,
                             @Value("${peergrab.mq.group.fund-event:peergrab-fund-event-consumer}") String group) {
        this.provider = provider;
        this.configuration = configuration;
        this.notificationHandler = notificationHandler;
        this.topic = topic;
        this.group = group;
    }

    @Scheduled(fixedDelayString = "${peergrab.mq.consumer-reconnect-ms:10000}", scheduler = "mqConsumerScheduler")
    public synchronized void ensureStarted() {
        if (consumer != null) return;
        try {
            start();
        } catch (Exception e) {
            log.warn("资金事件消费者启动失败，稍后重试 topic={}", topic, e);
        }
    }

    public void start() throws Exception {
        consumer = provider.newPushConsumerBuilder()
                .setClientConfiguration(configuration)
                .setConsumerGroup(group)
                .setSubscriptionExpressions(Collections.singletonMap(
                        topic, new FilterExpression("*", FilterExpressionType.TAG)))
                .setMessageListener(msg -> traceMessaging == null
                        ? consume(msg)
                        : traceMessaging.withConsumerSpan("fund-event.consume", topic,
                                msg.getProperties(), () -> consume(msg)))
                .build();
        log.info("资金事件消费者已启动 topic={} group={}", topic, group);
    }

    private ConsumeResult consume(MessageView msg) {
        String body = StandardCharsets.UTF_8.decode(msg.getBody()).toString();
        String tag = msg.getTag().orElse("UNKNOWN");
        MessagePayloadCodec.FundEvent event;
        try {
            event = MessagePayloadCodec.readFundEvent(body);
            if (!event.type().equals(tag)) {
                throw new IllegalArgumentException("MQ tag and payload type differ");
            }
        } catch (IllegalArgumentException e) {
            // No database scanner can recreate an already-SENT fund event; use MQ retry/DLQ.
            log.error("资金事件协议损坏，交由 MQ 死信处理 body={}", body, e);
            return ConsumeResult.FAILURE;
        }
        String msgKey = event.bizNo();
        try {
            notificationHandler.onEvent(msgKey, tag, event.errandId(), event.publisherId(),
                    event.runnerId(), event.amountCents(), event.commissionCents());
            return ConsumeResult.SUCCESS;
        } catch (RuntimeException e) {
            log.error("资金事件消费失败，交由 MQ 重试 msgKey={} body={}", msgKey, body, e);
            return ConsumeResult.FAILURE;
        }
    }

    @PreDestroy
    public synchronized void stop() throws Exception {
        if (consumer != null) {
            consumer.close();
        }
    }

}
