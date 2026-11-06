package com.peergrab.application.usecase;

import com.peergrab.domain.dispute.model.ArbitrationRecord;
import com.peergrab.domain.dispute.model.DisputeCase;
import com.peergrab.domain.dispute.ports.DisputeRepository;
import com.peergrab.domain.errand.model.ArbitrationFavor;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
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
        step = new ArbitrationRecordStep(disputes, ids, 0.05);
        dispute = new DisputeCase(5L, 7L, 1L, 1001L, "reason",
                DisputeCase.Status.ARBITRATING, Instant.now(), Instant.now());
    }

    @Test
    @DisplayName("RUNNER 全额：业务号 settle:{id}，佣金向下取整")
    void recordsRunnerFull() {
        assertTrue(step.complete(dispute, ArbitrationFavor.RUNNER, 1000L, "ok", 9001L));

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
        assertTrue(step.complete(dispute, ArbitrationFavor.PUBLISHER, 1000L, null, 9001L));

        ArbitrationRecord record = captureRecord();
        assertEquals(ArbitrationFavor.PUBLISHER, record.favor());
        assertEquals(0L, record.runnerGrossCents());
        assertEquals(1000L, record.publisherRefundCents());
        assertEquals("refund:7", record.bizNo());
    }

    @Test
    @DisplayName("同一争议重放：唯一键冲突返回 false，但争议仍收敛为 RESOLVED")
    void duplicateRecordReturnsFalseAndStillResolves() {
        when(disputes.insertArbitrationRecord(any())).thenReturn(false);

        assertFalse(step.complete(dispute, ArbitrationFavor.RUNNER, 1000L, null, 9001L));
        verify(disputes).resolve(5L);
    }

    @Test
    @DisplayName("SPLIT 不允许走本步骤，必须走原子资金步骤")
    void splitMustUseAtomicFundStep() {
        BizException error = assertThrows(BizException.class,
                () -> step.complete(dispute, ArbitrationFavor.SPLIT, 1000L, null, 9001L));
        assertEquals(ErrorCode.ARBITRATION_SPLIT_INVALID, error.code());
        verify(disputes, never()).insertArbitrationRecord(any());
    }

    private ArbitrationRecord captureRecord() {
        ArgumentCaptor<ArbitrationRecord> captor = ArgumentCaptor.forClass(ArbitrationRecord.class);
        verify(disputes).insertArbitrationRecord(captor.capture());
        return captor.getValue();
    }
}
