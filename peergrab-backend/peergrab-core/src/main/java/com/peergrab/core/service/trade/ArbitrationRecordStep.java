package com.peergrab.core.service.trade;

import com.peergrab.core.model.dispute.ArbitrationRecord;
import com.peergrab.core.model.dispute.DisputeCase;
import com.peergrab.core.model.errand.ArbitrationFavor;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.repository.dispute.DisputeRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/** Store the original adjudicator and the exact amounts posted by the financial transaction. */
@Component
public class ArbitrationRecordStep {
    private final DisputeRepository disputes;
    private final SnowflakeIdGenerator ids;

    public ArbitrationRecordStep(DisputeRepository disputes, SnowflakeIdGenerator ids) {
        this.disputes = disputes;
        this.ids = ids;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(DisputeCase dispute, ArbitrationFavor favor, long operatorId, String reason,
                       String bizNo, long runnerNet, long commission, long refund) {
        if (!disputes.insertArbitrationRecord(new ArbitrationRecord(ids.nextId(), dispute.id(),
                dispute.errandId(), operatorId, favor, runnerNet + commission, runnerNet,
                commission, refund, truncate(reason), bizNo, Instant.now())) || !disputes.resolve(dispute.id())) {
            throw new IllegalStateException("裁决记录与争议状态不一致 disputeId=" + dispute.id());
        }
    }

    /** Recover a record missed by the old two-transaction path using its actual ledger and status log. */
    @Transactional
    public void repair(DisputeCase dispute, Errand errand) {
        if (disputes.findArbitrationByDispute(dispute.id()).isPresent()) return;
        var decision = disputes.findHistoricalDecision(errand).orElseThrow(() ->
                new BizException(ErrorCode.ARBITRATION_NOT_FOUND, "原裁决凭据不足 disputeId=" + dispute.id()));
        if (disputes.insertArbitrationRecord(new ArbitrationRecord(ids.nextId(), dispute.id(), errand.id(),
                decision.operatorId(), decision.favor(), decision.runnerNet() + decision.commission(),
                decision.runnerNet(), decision.commission(), decision.refund(), null,
                decision.bizNo(), decision.decidedAt()))) {
            disputes.resolve(dispute.id());
        }
    }

    private static String truncate(String reason) {
        if (reason == null || reason.isBlank()) return null;
        String value = reason.strip();
        return value.substring(0, Math.min(500, value.length()));
    }
}
