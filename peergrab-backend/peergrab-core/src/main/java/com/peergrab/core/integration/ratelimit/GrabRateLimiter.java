package com.peergrab.core.integration.ratelimit;

/**
 * 抢单热点限流端口（P7）。
 *
 * 业务层只关心"这个任务的抢单请求是否允许继续"，不绑定具体治理组件。
 * 主实现是 Redis 令牌桶（跨实例共享）；本机固定窗口只作为 Redis 故障时的降级。
 */
public interface GrabRateLimiter {

    /**
     * @return true 表示允许继续进入信用校验、Redis Lua 和数据库 CAS；
     *         false 表示热点限流命中，应快速失败。
     */
    boolean tryPass(long errandId, long runnerId);
}
