package com.peergrab.core.service.query;

import com.peergrab.core.repository.wallet.WalletQueryRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

class WalletQueryServiceTest {

    @Test
    void cursor_keeps_full_snowflake_id_and_breaks_same_millisecond_ties() {
        WalletQueryRepository port = mock(WalletQueryRepository.class);
        WalletQueryService useCase = new WalletQueryService(port);
        Instant sameTime = Instant.parse("2026-09-27T02:03:04.123Z");
        long firstId = 9_223_372_036_854_775_000L;
        long lastId = firstId - 1;
        var first = row(firstId, sameTime);
        var last = row(lastId, sameTime);
        var next = row(lastId - 1, sameTime);
        when(port.ledgerByCursor(eq(1001L), isNull(), isNull(), eq(3)))
                .thenReturn(List.of(first, last, next));
        when(port.ledgerByCursor(eq(1001L), eq(sameTime), eq(lastId), eq(3)))
                .thenReturn(List.of(next));

        CursorPage<WalletQueryRepository.LedgerView> page1 = useCase.ledgerByCursor(1001L, "", 2);
        assertEquals(List.of(firstId, lastId), page1.items().stream().map(WalletQueryRepository.LedgerView::id).toList());
        assertNotNull(page1.nextCursor());

        CursorPage<WalletQueryRepository.LedgerView> page2 = useCase.ledgerByCursor(1001L, page1.nextCursor(), 2);
        assertEquals(List.of(lastId - 1), page2.items().stream().map(WalletQueryRepository.LedgerView::id).toList());
        assertNull(page2.nextCursor());
        verify(port).ledgerByCursor(1001L, sameTime, lastId, 3);
    }

    @Test
    void rejects_malformed_cursor() {
        WalletQueryService useCase = new WalletQueryService(mock(WalletQueryRepository.class));
        assertThrows(IllegalArgumentException.class, () -> useCase.ledgerByCursor(1L, "invalid!", 20));
    }

    private static WalletQueryRepository.LedgerView row(long id, Instant time) {
        return new WalletQueryRepository.LedgerView(id, time, "CREDIT", 100,
                "SETTLE", id, "settle:" + id, "USER");
    }
}
