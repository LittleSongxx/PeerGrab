package com.peergrab.core.integration.ranking;

import com.peergrab.core.model.credit.CreditRankingEntry;

import com.peergrab.core.integration.ranking.CreditRankingStore;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * ZSET 排行榜实现。key 按校区隔离：credit:rank:{campusId}。
 *
 * Redis 操作失败不上抛：排行榜是展示层能力，挂了不影响信用分本身
 * （分数事实在 MySQL）。每日校准 job 会重建 ZSET，短暂不一致可自愈。
 */
@Component
public class RedisCreditRankingAdapter implements CreditRankingStore {

    private static final String KEY_PREFIX = "credit:rank:";

    private final StringRedisTemplate redis;

    public RedisCreditRankingAdapter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public void update(long campusId, long userId, int score) {
        try {
            redis.opsForZSet().add(KEY_PREFIX + campusId, String.valueOf(userId), score);
        } catch (RuntimeException ignored) {
            // 排行榜降级不影响业务
        }
    }

    @Override
    public void replace(long campusId, List<CreditRankingEntry> entries) {
        String liveKey = KEY_PREFIX + campusId;
        if (entries.isEmpty()) {
            redis.delete(liveKey);
            return;
        }
        String stagingKey = liveKey + ":building:" + UUID.randomUUID();
        try {
            for (CreditRankingEntry entry : entries) {
                redis.opsForZSet().add(stagingKey, String.valueOf(entry.userId()), entry.score());
            }
            // 同一个 Redis 内 RENAME 是原子操作，读者看不到半张榜单。
            redis.rename(stagingKey, liveKey);
        } finally {
            redis.delete(stagingKey);
        }
    }

    @Override
    public List<CreditRankingEntry> top(long campusId, int limit) {
        List<CreditRankingEntry> result = new ArrayList<>();
        try {
            Set<ZSetOperations.TypedTuple<String>> tuples =
                    redis.opsForZSet().reverseRangeWithScores(KEY_PREFIX + campusId, 0, limit - 1L);
            if (tuples != null) {
                for (var t : tuples) {
                    result.add(new CreditRankingEntry(Long.parseLong(t.getValue()), t.getScore().intValue()));
                }
            }
        } catch (RuntimeException ignored) {
            // 降级返回空榜
        }
        return result;
    }
}
