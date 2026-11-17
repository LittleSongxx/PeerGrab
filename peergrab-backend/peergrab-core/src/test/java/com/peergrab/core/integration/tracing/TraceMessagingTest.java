package com.peergrab.core.integration.tracing;

import java.util.HashMap;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TraceMessagingTest {

    @Test
    @DisplayName("tracing 关闭时所有传播方法都是 no-op，业务调用照常执行")
    void disabledTracingIsNoOp() {
        TraceMessaging messaging = new TraceMessaging((Tracer) null, (Propagator) null);

        assertFalse(messaging.isEnabled());
        assertTrue(messaging.currentHeaders().isEmpty());
        assertNull(messaging.startConsumerSpan("consume", Map.of("b3", "anything")));
        assertNull(messaging.withSpan(null));
        assertDoesNotThrow(() -> messaging.endSpan(null));
        assertEquals(7, messaging.withConsumerSpan("consume", "topic", Map.of(), () -> 7));
        assertNull(messaging.startProducerSpan("produce", "topic"));
    }

    @Test
    @DisplayName("生产端：当前 span 上下文被注入为 MQ properties（格式由 Propagator 决定）")
    void injectsCurrentSpanContextIntoHeaders() {
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class);
        TraceContext context = mock(TraceContext.class);
        when(tracer.currentSpan()).thenReturn(span);
        when(span.isNoop()).thenReturn(false);
        when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn("trace-1");
        when(context.spanId()).thenReturn("span-1");

        FakePropagator propagator = new FakePropagator();
        TraceMessaging messaging = new TraceMessaging(tracer, propagator);

        Map<String, String> headers = messaging.currentHeaders();

        assertEquals(Map.of("b3", "trace-1-span-1"), headers);
        assertEquals("trace-1", propagator.injectedContext.traceId());
    }

    @Test
    @DisplayName("生产端：注入失败只丢追踪头，不抛出")
    void headerInjectionFailureIsSwallowed() {
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class);
        TraceContext context = mock(TraceContext.class);
        when(tracer.currentSpan()).thenReturn(span);
        when(span.isNoop()).thenReturn(false);
        when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn("trace-2");
        Propagator propagator = mock(Propagator.class);
        doThrow(new IllegalStateException("boom"))
                .when(propagator).inject(any(TraceContext.class), any(), any());

        TraceMessaging messaging = new TraceMessaging(tracer, propagator);

        assertTrue(messaging.currentHeaders().isEmpty());
    }

    @Test
    @DisplayName("消费端：从 MQ 属性提取上下文，建 CONSUMER span，scope 关闭且 span 结束")
    void startsConsumerSpanFromCarrierAndClosesScopeAndSpan() {
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class);
        Span.Builder builder = mock(Span.Builder.class);
        Tracer.SpanInScope scope = mock(Tracer.SpanInScope.class);
        Propagator propagator = mock(Propagator.class);
        when(propagator.fields()).thenReturn(List.of("b3", "traceparent"));
        when(propagator.extract(anyCarrier(), anyGetter())).thenReturn(builder);
        when(builder.name("timeout.consume")).thenReturn(builder);
        when(builder.kind(Span.Kind.CONSUMER)).thenReturn(builder);
        when(builder.start()).thenReturn(span);
        when(tracer.withSpan(span)).thenReturn(scope);

        TraceMessaging messaging = new TraceMessaging(tracer, propagator);

        int result = messaging.withConsumerSpan("timeout.consume", "errand-confirm-timeout",
                Map.of("b3", "trace-3-span-3"), () -> 42);

        assertEquals(42, result);
        verify(span).tag("messaging.system", "rocketmq");
        verify(span).tag("messaging.destination", "errand-confirm-timeout");
        verify(scope).close();
        verify(span).end();
    }

    @Test
    @DisplayName("消费端：消息没有追踪头时新建根 span，而不是复用随机上下文")
    void startsRootConsumerSpanWhenCarrierHasNoTraceHeaders() {
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class);
        Span.Builder builder = mock(Span.Builder.class);
        Tracer.SpanInScope scope = mock(Tracer.SpanInScope.class);
        Propagator propagator = mock(Propagator.class);
        when(propagator.fields()).thenReturn(List.of("b3", "traceparent"));
        when(tracer.spanBuilder()).thenReturn(builder);
        when(builder.setNoParent()).thenReturn(builder);
        when(builder.name("fund-event.consume")).thenReturn(builder);
        when(builder.kind(Span.Kind.CONSUMER)).thenReturn(builder);
        when(builder.start()).thenReturn(span);
        when(tracer.withSpan(span)).thenReturn(scope);

        TraceMessaging messaging = new TraceMessaging(tracer, propagator);

        int result = messaging.withConsumerSpan("fund-event.consume", "errand-fund-event",
                Map.of("other-property", "value"), () -> 1);

        assertEquals(1, result);
        verify(propagator, never()).extract(anyCarrier(), anyGetter());
        verify(scope).close();
        verify(span).end();
    }

    @Test
    @DisplayName("消费端：业务异常打标到 span 后原样抛出，scope 与 span 仍然收尾")
    void consumerSpanRecordsBusinessFailureAndEndsSpan() {
        Tracer tracer = mock(Tracer.class);
        Span span = mock(Span.class);
        Span.Builder builder = mock(Span.Builder.class);
        Tracer.SpanInScope scope = mock(Tracer.SpanInScope.class);
        Propagator propagator = mock(Propagator.class);
        when(propagator.fields()).thenReturn(List.of("b3"));
        when(propagator.extract(anyCarrier(), anyGetter())).thenReturn(builder);
        when(builder.name(anyString())).thenReturn(builder);
        when(builder.kind(Span.Kind.CONSUMER)).thenReturn(builder);
        when(builder.start()).thenReturn(span);
        when(tracer.withSpan(span)).thenReturn(scope);

        TraceMessaging messaging = new TraceMessaging(tracer, propagator);
        IllegalStateException failure = new IllegalStateException("business failure");

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> messaging.withConsumerSpan("timeout.consume", "topic",
                        Map.of("b3", "trace-4-span-4"), () -> {
                            throw failure;
                        }));

        assertEquals(failure, thrown);
        verify(span).error(failure);
        verify(scope).close();
        verify(span).end();
    }

    private static Map<String, String> anyCarrier() {
        return any();
    }

    @SuppressWarnings("unchecked")
    private static Propagator.Getter<Map<String, String>> anyGetter() {
        return any(Propagator.Getter.class);
    }

    /** 轻量 Propagator 替身：验证“格式由 Propagator 决定”的注入路径，不需要启动 Brave。 */
    private static final class FakePropagator implements Propagator {

        private TraceContext injectedContext;

        @Override
        public List<String> fields() {
            return List.of("b3");
        }

        @Override
        public <C> void inject(TraceContext context, C carrier, Setter<C> setter) {
            this.injectedContext = context;
            setter.set(carrier, "b3", context.traceId() + "-" + context.spanId());
        }

        @Override
        public <C> Span.Builder extract(C carrier, Getter<C> getter) {
            return null;
        }
    }
}
