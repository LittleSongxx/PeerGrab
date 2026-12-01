package com.peergrab.core.integration.messaging;

import com.peergrab.core.integration.tracing.TraceMessaging;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.message.MessageBuilder;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.SendReceipt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 生产端追踪头注入：确认 TraceMessaging 提供的传播头被写进 RocketMQ message properties，
 * 而不是只挂在内存 Map 里。消费端提取路径由 TraceMessagingTest 覆盖。
 */
class RocketMqDelayMessageAdapterTraceTest {

    @Test
    @DisplayName("发送定时消息时把追踪头写成 RocketMQ properties")
    void addsTraceHeadersToRocketMqMessageProperties() throws Exception {
        ClientServiceProvider provider = mock(ClientServiceProvider.class);
        Producer producer = mock(Producer.class);
        MessageBuilder builder = mock(MessageBuilder.class, RETURNS_SELF);
        Message message = mock(Message.class);
        when(provider.newMessageBuilder()).thenReturn(builder);
        when(builder.build()).thenReturn(message);
        when(producer.send(message)).thenReturn(mock(SendReceipt.class));

        TraceMessaging traceMessaging = mock(TraceMessaging.class);
        when(traceMessaging.currentHeaders()).thenReturn(Map.of("b3", "trace-1-span-1"));

        RocketMqDelayMessageAdapter adapter = new RocketMqDelayMessageAdapter(
                provider, producer, 0L, System::currentTimeMillis);
        adapter.setTraceMessaging(traceMessaging);

        adapter.send("errand-confirm-timeout", "timeout:10001:0", "{}",
                Instant.now().plusSeconds(5));

        verify(builder).addProperty("b3", "trace-1-span-1");
        verify(producer).send(message);
    }

    @Test
    @DisplayName("没有 tracing 时不写任何额外 properties，消息形态与旧版一致")
    void noTraceMessagingMeansNoExtraProperties() throws Exception {
        ClientServiceProvider provider = mock(ClientServiceProvider.class);
        Producer producer = mock(Producer.class);
        MessageBuilder builder = mock(MessageBuilder.class, RETURNS_SELF);
        Message message = mock(Message.class);
        when(provider.newMessageBuilder()).thenReturn(builder);
        when(builder.build()).thenReturn(message);
        when(producer.send(message)).thenReturn(mock(SendReceipt.class));

        RocketMqDelayMessageAdapter adapter = new RocketMqDelayMessageAdapter(
                provider, producer, 0L, System::currentTimeMillis);

        adapter.send("errand-confirm-timeout", "timeout:10001:0", "{}",
                Instant.now().plusSeconds(5));

        verify(builder, org.mockito.Mockito.never())
                .addProperty(org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString());
        verify(producer).send(message);
    }
}
