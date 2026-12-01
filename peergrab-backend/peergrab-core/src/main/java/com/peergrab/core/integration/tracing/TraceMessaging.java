package com.peergrab.core.integration.tracing;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * RocketMQ 消息的链路追踪传播（Micrometer Tracing + Brave，出口 Zipkin）。
 *
 * <p>设计约束：
 * <ul>
 *   <li><b>默认完全 no-op</b>：只有 {@code management.tracing.enabled=true} 时 Spring Boot
 *      才装配真实的 {@link Tracer}/{@link Propagator}。关闭时容器里只有
 *      {@link Tracer#NOOP}（Boot 3.2+ 的 NoopTracerAutoConfiguration 会注册它），
 *      本类在构造时把它归为“未启用”，所有方法返回 null/空 Map，绝不让追踪拖累主链路。</li>
 *   <li><b>传播格式由 Boot 决定</b>：不硬编码 B3/W3C，统一走 {@link Propagator}，
 *      由 {@code management.tracing.propagation.type} 决定实际头名；发送与消费两侧
 *      使用同一个 Propagator，因此不会出现“生产写 b3、消费读 traceparent”的错配。</li>
 *   <li><b>任何追踪异常都不影响业务</b>：注入/提取失败只降级为“没有追踪头”，
 *      RocketMQ 的收发、ACK/重试语义完全不变。</li>
 * </ul>
 *
 * <p>用法：
 * <pre>
 *   生产端：Map&lt;String,String&gt; headers = traceMessaging.currentHeaders();
 *           for (var h : headers.entrySet()) builder.addProperty(h.getKey(), h.getValue());
 *   消费端：traceMessaging.withConsumerSpan("timeout.consume", topic, msg.getProperties(),
 *                                           () -&gt; handle(msg));
 * </pre>
 */
@Component
public class TraceMessaging {

    private static final Logger log = LoggerFactory.getLogger(TraceMessaging.class);

    private final Tracer tracer;
    private final Propagator propagator;
    private final MapGetter mapGetter = new MapGetter();

    @Autowired
    public TraceMessaging(ObjectProvider<Tracer> tracerProvider,
                          ObjectProvider<Propagator> propagatorProvider) {
        this(tracerProvider.getIfAvailable(), propagatorProvider.getIfAvailable());
    }

    /** 测试可见构造：传 null 即等价于 tracing 关闭。 */
    TraceMessaging(Tracer tracer, Propagator propagator) {
        this.tracer = tracer == null || tracer == Tracer.NOOP ? null : tracer;
        this.propagator = propagator == null || propagator == Propagator.NOOP ? null : propagator;
    }

    /** tracing 是否真正启用；关闭时所有传播方法退化为 no-op。 */
    public boolean isEnabled() {
        return tracer != null;
    }

    /**
     * 生产端：把当前线程的 span 上下文注入成可放进 MQ 消息 properties 的字符串头。
     * 没有当前 span（或 tracing 关闭）时返回空 Map。
     */
    public Map<String, String> currentHeaders() {
        if (tracer == null) {
            return Map.of();
        }
        try {
            Span span = tracer.currentSpan();
            if (span == null || span.isNoop()) {
                return Map.of();
            }
            TraceContext context = span.context();
            if (context == null || context.traceId() == null) {
                return Map.of();
            }
            if (propagator == null) {
                return Map.of();
            }
            Map<String, String> headers = new LinkedHashMap<>();
            propagator.inject(context, headers, (carrier, key, value) -> carrier.put(key, value));
            return headers.isEmpty() ? Map.of() : Collections.unmodifiableMap(headers);
        } catch (RuntimeException e) {
            // 追踪是旁路：注入失败只丢追踪头，消息照常发送。
            log.debug("注入 MQ 追踪头失败，按无追踪头继续发送", e);
            return Map.of();
        }
    }

    /**
     * 消费端：从 MQ properties 提取上游上下文并启动一个 CONSUMER span。
     * 没有可用追踪头时启动新链路的根 span；tracing 关闭时返回 null。
     */
    public Span startConsumerSpan(String operationName, Map<String, String> properties) {
        if (tracer == null) {
            return null;
        }
        try {
            Span.Builder builder = extract(properties);
            if (builder == null) {
                builder = tracer.spanBuilder().setNoParent();
            }
            if (operationName != null) {
                builder = builder.name(operationName);
            }
            return builder.kind(Span.Kind.CONSUMER).start();
        } catch (RuntimeException e) {
            log.warn("从 MQ 属性提取链路上下文失败，改为新建链路 operation={}", operationName, e);
            return startRootSpan(operationName, Span.Kind.CONSUMER);
        }
    }

    /**
     * 生产端：给没有上游 span 的定时/批处理发送建立 PRODUCER 根 span
     * （例如 worker outbox 投递任务），让“投递 → 消费”仍能串成一条链。
     */
    public Span startProducerSpan(String operationName, String destination) {
        if (tracer == null) {
            return null;
        }
        try {
            Span.Builder builder = tracer.spanBuilder().setNoParent();
            if (operationName != null) {
                builder = builder.name(operationName);
            }
            if (destination != null && !destination.isBlank()) {
                builder = builder.remoteServiceName(destination);
            }
            return builder.kind(Span.Kind.PRODUCER).start();
        } catch (RuntimeException e) {
            log.debug("启动 MQ 生产端 span 失败，按无 span 继续发送", e);
            return null;
        }
    }

    /**
     * 把 span 设为当前线程的 scope。span/tracing 为 null 时返回 null，
     * 调用方只需在 finally 里对返回值判空后 close。
     */
    public Tracer.SpanInScope withSpan(Span span) {
        if (span == null || tracer == null) {
            return null;
        }
        try {
            return tracer.withSpan(span);
        } catch (RuntimeException e) {
            log.debug("设置追踪 scope 失败", e);
            return null;
        }
    }

    /** 结束 span；空值/关闭时安全无操作。 */
    public void endSpan(Span span) {
        if (span == null) {
            return;
        }
        try {
            span.end();
        } catch (RuntimeException e) {
            log.debug("结束追踪 span 失败", e);
        }
    }

    /**
     * 消费端便捷封装：提取上下文 → 建 span → scope 内执行业务 → 异常打标 → finally 关 scope/结束 span。
     * 追踪关闭时等价于直接执行 {@code action}。
     */
    public <T> T withConsumerSpan(String operationName, String destination,
                                  Map<String, String> properties, Supplier<T> action) {
        return runInSpan(startConsumerSpan(operationName, properties), destination, action);
    }

    private <T> T runInSpan(Span span, String destination, Supplier<T> action) {
        if (span == null) {
            return action.get();
        }
        tagDestination(span, destination);
        Tracer.SpanInScope scope = withSpan(span);
        try {
            return action.get();
        } catch (RuntimeException e) {
            span.error(e);
            throw e;
        } finally {
            if (scope != null) {
                try {
                    scope.close();
                } catch (RuntimeException e) {
                    log.debug("关闭追踪 scope 失败", e);
                }
            }
            endSpan(span);
        }
    }

    private void tagDestination(Span span, String destination) {
        if (destination == null || destination.isBlank()) {
            return;
        }
        try {
            span.tag("messaging.system", "rocketmq");
            span.tag("messaging.destination", destination);
        } catch (RuntimeException e) {
            log.debug("打 messaging 标签失败", e);
        }
    }

    private Span.Builder extract(Map<String, String> properties) {
        if (propagator == null || properties == null || properties.isEmpty()) {
            return null;
        }
        List<String> fields = propagator.fields();
        if (fields != null && !fields.isEmpty()) {
            boolean containsTraceField = false;
            for (String field : fields) {
                if (properties.containsKey(field)) {
                    containsTraceField = true;
                    break;
                }
            }
            if (!containsTraceField) {
                return null;
            }
        }
        return propagator.extract(properties, mapGetter);
    }

    private Span startRootSpan(String operationName, Span.Kind kind) {
        try {
            Span.Builder builder = tracer.spanBuilder().setNoParent();
            if (operationName != null) {
                builder = builder.name(operationName);
            }
            return builder.kind(kind).start();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Micrometer 1.5 的 Getter 只要求按 key 取值；B3/W3C 的具体头名由 Propagator 决定。 */
    private static final class MapGetter implements Propagator.Getter<Map<String, String>> {
        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier.get(key);
        }
    }
}
