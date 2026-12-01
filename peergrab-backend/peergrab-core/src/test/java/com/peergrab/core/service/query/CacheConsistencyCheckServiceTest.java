package com.peergrab.core.service.query;

import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.integration.cache.ErrandCache;
import com.peergrab.core.repository.errand.ErrandQueryRepository;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.repository.errand.SyncDiffRepository;
import com.peergrab.shared.Money;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class CacheConsistencyCheckServiceTest {

    @Test
    void failed_eviction_is_recorded_as_unfixed() {
        ErrandQueryRepository query = mock(ErrandQueryRepository.class);
        ErrandRepository repository = mock(ErrandRepository.class);
        ErrandCache cache = mock(ErrandCache.class);
        SyncDiffRepository diffs = mock(SyncDiffRepository.class);
        when(query.sampleIds(1)).thenReturn(List.of(42L));
        when(cache.mightExist(42)).thenReturn(true);
        when(cache.get(42)).thenReturn(Optional.of(new ErrandCache.CachedErrand(
                "{\"status\":\"SETTLED\",\"version\":1,\"rewardCents\":500}",
                System.currentTimeMillis() + 1_000, false)));
        when(repository.findById(42)).thenReturn(Optional.of(Errand.rehydrate(
                42, 1, 1001, ErrandType.DELIVERY, "测试任务", Money.ofCents(500), 1,
                null, ErrandStatus.PUBLISHED, 0, 0, 1, null, null)));
        doThrow(new IllegalStateException("Redis unavailable")).when(cache).evict(42);

        assertEquals(1, new CacheConsistencyCheckService(query, repository, cache, diffs, 1).runOnce());

        verify(diffs).record(any(Instant.class), eq(42L), eq("status"),
                eq("PUBLISHED"), eq("SETTLED"), eq(false));
    }

    @Test
    void successful_eviction_is_recorded_as_fixed() {
        ErrandQueryRepository query = mock(ErrandQueryRepository.class);
        ErrandRepository repository = mock(ErrandRepository.class);
        ErrandCache cache = mock(ErrandCache.class);
        SyncDiffRepository diffs = mock(SyncDiffRepository.class);
        when(query.sampleIds(1)).thenReturn(List.of(42L));
        when(cache.mightExist(42)).thenReturn(true);
        when(cache.get(42)).thenReturn(Optional.of(new ErrandCache.CachedErrand(
                "{\"status\":\"SETTLED\",\"version\":1,\"rewardCents\":500}",
                System.currentTimeMillis() + 1_000, false)));
        when(repository.findById(42)).thenReturn(Optional.of(Errand.rehydrate(
                42, 1, 1001, ErrandType.DELIVERY, "测试任务", Money.ofCents(500), 1,
                null, ErrandStatus.PUBLISHED, 0, 0, 1, null, null)));

        assertEquals(1, new CacheConsistencyCheckService(query, repository, cache, diffs, 1).runOnce());

        var order = inOrder(cache, diffs);
        order.verify(cache).evict(42);
        order.verify(diffs).record(any(Instant.class), eq(42L), eq("status"),
                eq("PUBLISHED"), eq("SETTLED"), eq(true));
    }
    @Test
    void negative_cache_for_an_existing_task_is_evicted_and_recorded() {
        ErrandQueryRepository query = mock(ErrandQueryRepository.class);
        ErrandRepository repository = mock(ErrandRepository.class);
        ErrandCache cache = mock(ErrandCache.class);
        SyncDiffRepository diffs = mock(SyncDiffRepository.class);
        when(query.sampleIds(1)).thenReturn(List.of(42L));
        when(cache.mightExist(42)).thenReturn(true);
        when(cache.get(42)).thenReturn(Optional.of(new ErrandCache.CachedErrand(
                null, System.currentTimeMillis() + 1_000, true)));
        when(repository.findById(42)).thenReturn(Optional.of(Errand.rehydrate(
                42, 1, 1001, ErrandType.DELIVERY, "测试任务", Money.ofCents(500), 1,
                null, ErrandStatus.PUBLISHED, 0, 0, 1, null, null)));

        assertEquals(1, new CacheConsistencyCheckService(query, repository, cache, diffs, 1).runOnce());

        verify(cache).evict(42);
        verify(diffs).record(any(Instant.class), eq(42L), eq("existence"),
                eq("PRESENT"), eq("ABSENT"), eq(true));
    }

    @Test
    void bloom_miss_for_a_sampled_db_task_is_re_registered_and_recorded() {
        ErrandQueryRepository query = mock(ErrandQueryRepository.class);
        ErrandRepository repository = mock(ErrandRepository.class);
        ErrandCache cache = mock(ErrandCache.class);
        SyncDiffRepository diffs = mock(SyncDiffRepository.class);
        when(query.sampleIds(1)).thenReturn(List.of(42L));
        when(cache.get(42)).thenReturn(Optional.empty());
        when(cache.mightExist(42)).thenReturn(false);
        when(cache.registerExisting(42)).thenReturn(true);

        assertEquals(1, new CacheConsistencyCheckService(query, repository, cache, diffs, 1).runOnce());

        var order = inOrder(cache, diffs);
        order.verify(cache).registerExisting(42);
        order.verify(diffs).record(any(Instant.class), eq(42L), eq("bloom"),
                eq("PRESENT"), eq("MISSING"), eq(true));
        verify(repository, never()).findById(42);
    }
}
