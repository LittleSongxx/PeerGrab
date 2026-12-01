package com.peergrab.core.service.trade;

import com.peergrab.core.integration.cache.CacheEvictionScheduler;
import com.peergrab.core.integration.cache.ErrandCache;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class CacheEvictSupportTest {

    @Test
    void failed_eviction_is_counted_without_changing_committed_business_result() {
        ErrandCache cache = mock(ErrandCache.class);
        doThrow(new IllegalStateException("Redis unavailable")).when(cache).evict(42);
        CacheEvictSupport support = new CacheEvictSupport(
                cache, mock(CacheEvictionScheduler.class), 500, false);

        assertDoesNotThrow(() -> support.evictAfterCommit(42));

        assertEquals(1, support.evictFailureCount());
    }
}
