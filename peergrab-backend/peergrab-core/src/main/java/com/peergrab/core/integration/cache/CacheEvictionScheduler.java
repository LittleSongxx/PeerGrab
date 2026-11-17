package com.peergrab.core.integration.cache;

import java.time.Instant;

/**
 * 延迟双删调度接口：业务服务只传任务与目标时刻。
 * MQ 实现与 Noop 实现按配置装配；消息 Topic 在此集中定义。
 */
public interface CacheEvictionScheduler {

    /** 延迟双删的 topic（DELAY 类型） */
    String TOPIC_CACHE_EVICT = "errand-cache-evict";

    void scheduleEvict(long errandId, Instant deliverAt);
}
