package com.peergrab.worker;

import com.peergrab.core.service.trade.TimeoutTransferService;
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
 * 超时消息消费者——超时流转的主通道。
 *
 * 消息可能重复投递（MQ 语义是 at-least-once），所以这里完全依赖
 * TimeoutTransferService 的幂等三件套，消费端自己不做去重判断。
 *
 * 异常处理原则：业务判定为"已失效"的消息要 ACK（SUCCESS），否则会无限重投；
 * 只有真正的系统异常才返回 FAILURE 让 MQ 重试。把这两者搞混是消费端最常见的错误——
 * 前者会导致同一条消息永远在重试队列里打转。
 */
@Component
@WorkerRole("critical")
@ConditionalOnProperty(name = "peergrab.mq.enabled", havingValue = "true")
public class TimeoutTransferConsumer {

    private static final Logger log = LoggerFactory.getLogger(TimeoutTransferConsumer.class);

    private final ClientServiceProvider provider;
    private final ClientConfiguration configuration;
    private final TimeoutTransferService timeoutTransferService;
    private final String topic;
    private final String group;

    private PushConsumer consumer;

    /** 可选注入：tracing 关闭时为 no-op，毒消息与 ACK/重试语义完全不变。 */
    private TraceMessaging traceMessaging;

    @Autowired(required = false)
    public void setTraceMessaging(TraceMessaging traceMessaging) {
        this.traceMessaging = traceMessaging;
    }

    public TimeoutTransferConsumer(ClientServiceProvider provider,
                                   ClientConfiguration configuration,
                                   TimeoutTransferService timeoutTransferService,
                                   @Value("${peergrab.mq.topic.confirm-timeout:errand-confirm-timeout}") String topic,
                                   @Value("${peergrab.mq.group.confirm-timeout:peergrab-timeout-consumer}") String group) {
        this.provider = provider;
        this.configuration = configuration;
        this.timeoutTransferService = timeoutTransferService;
        this.topic = topic;
        this.group = group;
    }

    @Scheduled(fixedDelayString = "${peergrab.mq.consumer-reconnect-ms:10000}", scheduler = "mqConsumerScheduler")
    public synchronized void ensureStarted() {
        if (consumer != null) return;
        try {
            start();
        } catch (Exception e) {
            log.warn("超时流转消费者启动失败，稍后重试 topic={}", topic, e);
        }
    }

    public void start() throws Exception {
        consumer = provider.newPushConsumerBuilder()
                .setClientConfiguration(configuration)
                .setConsumerGroup(group)
                .setSubscriptionExpressions(Collections.singletonMap(
                        topic, new FilterExpression("*", FilterExpressionType.TAG)))
                .setMessageListener(view -> traceMessaging == null
                        ? consume(view)
                        : traceMessaging.withConsumerSpan("timeout-transfer.consume", topic,
                                view.getProperties(), () -> consume(view)))
                .build();
        log.info("超时消息消费者已启动 topic={} group={}", topic, group);
    }

    private ConsumeResult consume(MessageView view) {
        String body = StandardCharsets.UTF_8.decode(view.getBody()).toString();
        MessagePayloadCodec.Timeout payload;
        try {
            payload = MessagePayloadCodec.readTimeout(body);
        } catch (IllegalArgumentException e) {
            // The database timeout scanner remains authoritative for malformed wakeups.
            log.error("超时流转毒消息，丢弃 body={}", body, e);
            return ConsumeResult.SUCCESS;
        }
        try {
            long errandId = payload.errandId();
            int round = payload.round();
            var outcome = timeoutTransferService.handleTimeout(errandId, round);
            log.debug("超时消息处理完成 errandId={} round={} outcome={}", errandId, round, outcome);
            // 无论 TRANSFERRED / REVERTED / SKIPPED 都要 ACK：
            // SKIPPED 是幂等生效的正常结果，不 ACK 会导致消息无限重投
            return ConsumeResult.SUCCESS;
        } catch (RuntimeException e) {
            // 只有系统异常才交给 MQ 重试
            log.error("超时消息处理异常，交由 MQ 重试 body={}", body, e);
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
