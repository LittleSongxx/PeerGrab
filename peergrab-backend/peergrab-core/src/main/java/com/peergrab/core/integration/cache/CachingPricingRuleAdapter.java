package com.peergrab.core.integration.cache;

import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.model.pricing.PricingRule;
import com.peergrab.core.repository.pricing.PricingRuleRepository;
import com.peergrab.core.repository.pricing.JdbcPricingRuleRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 计价规则的进程内 TTL 缓存。
 *
 * <p>报价在发布与详情两条热路径上都会读规则；规则是运营低频变更的配置，
 * 每单回源不值得。这里做 read-through + 过期时间，TTL 由
 * {@code peergrab.pricing.cache-ttl-seconds} 控制；TTL&lt;=0 时等价于关闭缓存。
 * 缓存未命中/过期回源后即使规则刚被停用也有最多一个 TTL 的滞后——报价是展示与
 * 托管金额的来源，停用规则属于运维操作，接受这个量级的延迟。</p>
 */
@Component
@Primary
public class CachingPricingRuleAdapter implements PricingRuleRepository {

    private record CachedRule(Optional<PricingRule> rule, long expiresAtMillis) {}

    private final JdbcPricingRuleRepository delegate;
    private final long ttlMillis;
    private final ConcurrentHashMap<String, CachedRule> cache = new ConcurrentHashMap<>();

    public CachingPricingRuleAdapter(JdbcPricingRuleRepository delegate,
                                     @Value("${peergrab.pricing.cache-ttl-seconds:60}") long ttlSeconds) {
        this.delegate = delegate;
        this.ttlMillis = Math.max(0L, ttlSeconds) * 1000L;
    }

    @Override
    public Optional<PricingRule> findActive(long campusId, ErrandType errandType) {
        if (ttlMillis <= 0) {
            return delegate.findActive(campusId, errandType);
        }
        String key = campusId + "|" + errandType.name();
        long now = System.currentTimeMillis();
        CachedRule cached = cache.get(key);
        if (cached != null && cached.expiresAtMillis() > now) {
            return cached.rule();
        }
        Optional<PricingRule> loaded = delegate.findActive(campusId, errandType);
        cache.put(key, new CachedRule(loaded, now + ttlMillis));
        return loaded;
    }
}
