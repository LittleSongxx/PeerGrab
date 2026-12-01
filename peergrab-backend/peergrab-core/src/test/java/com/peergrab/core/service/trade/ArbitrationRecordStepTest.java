package com.peergrab.core.service.trade;

import com.peergrab.core.model.dispute.ArbitrationRecord;
import com.peergrab.core.model.dispute.DisputeCase;
import com.peergrab.core.repository.dispute.DisputeRepository;
import com.peergrab.core.model.errand.ArbitrationFavor;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ArbitrationRecordStepTest {

    private DisputeRepository disputes;
    private SnowflakeIdGenerator ids;
    private ArbitrationRecordStep step;
    private DisputeCase dispute;

    @BeforeEach
    void setUp() {
        disputes = mock(DisputeRepository.class);
        ids = mock(SnowflakeIdGenerator.class);
        when(ids.nextId()).thenReturn(99L);
        when(disputes.insertArbitrationRecord(any())).thenReturn(true);
        when(disputes.resolve(5L)).thenReturn(true);
        step = new ArbitrationRecordStep(disputes, ids);
        dispute = new DisputeCase(5L, 7L, 1L, 1001L, "reason",
                DisputeCase.Status.ARBITRATING, Instant.now(), Instant.now());
    }

    @Test
    @DisplayName("RUNNER 全额：业务号 settle:{id}，佣金向下取整")
    void recordsRunnerFull() {
        step.record(dispute, ArbitrationFavor.RUNNER, 9001L, "ok", "settle:7", 950, 50, 0);

        ArbitrationRecord record = captureRecord();
        assertEquals(ArbitrationFavor.RUNNER, record.favor());
        assertEquals(1000L, record.runnerGrossCents());
        assertEquals(950L, record.runnerNetCents());
        assertEquals(50L, record.commissionCents());
        assertEquals(0L, record.publisherRefundCents());
        assertEquals("settle:7", record.bizNo());
        verify(disputes).resolve(5L);
    }

    @Test
    @DisplayName("PUBLISHER 全额：业务号 refund:{id}，全部退款无佣金")
    void recordsPublisherFull() {
        step.record(dispute, ArbitrationFavor.PUBLISHER, 9001L, null, "refund:7", 0, 0, 1000);

        ArbitrationRecord record = captureRecord();
        assertEquals(ArbitrationFavor.PUBLISHER, record.favor());
        assertEquals(0L, record.runnerGrossCents());
        assertEquals(1000L, record.publisherRefundCents());
        assertEquals("refund:7", record.bizNo());
    }

    @Test
    @DisplayName("裁决记录冲突时回滚资金事务")
    void duplicateRecordAbortsDecision() {
        when(disputes.insertArbitrationRecord(any())).thenReturn(false);

        assertThrows(RuntimeException.class,
                () -> step.record(dispute, ArbitrationFavor.RUNNER, 9001L, null, "settle:7", 950, 50, 0));
        verify(disputes, never()).resolve(5L);
    }

    @Test
    @DisplayName("拆分裁决保留资金步骤传入的实际金额与原因")
    void recordsActualSplit() {
        step.record(dispute, ArbitrationFavor.SPLIT, 9001L, "split", "arbitrate-split:7", 501, 26, 473);
        var decision = captureRecord();
        assertEquals(527, decision.runnerGrossCents());
        assertEquals(473, decision.publisherRefundCents());
        assertEquals("split", decision.reason());
    }

    private ArbitrationRecord captureRecord() {
        ArgumentCaptor<ArbitrationRecord> captor = ArgumentCaptor.forClass(ArbitrationRecord.class);
        verify(disputes).insertArbitrationRecord(captor.capture());
        return captor.getValue();
    }
}
