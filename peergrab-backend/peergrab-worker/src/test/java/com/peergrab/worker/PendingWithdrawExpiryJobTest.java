package com.peergrab.worker;

import com.peergrab.core.service.trade.ExpirePendingWithdrawService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/** 超时提现清理 job 的调度壳：开关、批大小透传、异常隔离。 */
class PendingWithdrawExpiryJobTest {

    private final ExpirePendingWithdrawService service = mock(ExpirePendingWithdrawService.class);

    @Test
    @DisplayName("开启时按配置天数/批次调用用例")
    void expiresWhenEnabled() {
        when(service.expireOlderThan(7, 500)).thenReturn(3);
        PendingWithdrawExpiryJob job = new PendingWithdrawExpiryJob(service, true, 7, 500);
        assertEquals(3, job.expire());
        verify(service).expireOlderThan(7, 500);
    }

    @Test
    @DisplayName("关闭时不做任何事")
    void disabledSkipsEverything() {
        PendingWithdrawExpiryJob job = new PendingWithdrawExpiryJob(service, false, 7, 500);
        assertEquals(0, job.expire());
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("用例异常只告警，job 不抛出")
    void useCaseFailureIsIsolated() {
        when(service.expireOlderThan(7, 500)).thenThrow(new IllegalStateException("db down"));
        PendingWithdrawExpiryJob job = new PendingWithdrawExpiryJob(service, true, 7, 500);
        assertEquals(0, job.expire());
    }
}
