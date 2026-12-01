package com.peergrab.core.repository.dispute;


import com.peergrab.core.model.dispute.ArbitrationRecord;
import com.peergrab.core.model.dispute.DisputeCase;
import com.peergrab.core.model.dispute.DisputeEvidence;
import com.peergrab.core.model.errand.ArbitrationFavor;
import com.peergrab.core.model.errand.Errand;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 争议仓储端口（V3 dispute 表）。
 *
 * <p>幂等由数据库唯一键终裁：dispute_case(errand_id)、arbitration_record(dispute_id) 与
 * arbitration_record(biz_no)；写入冲突返回 false 而不是先查后插。</p>
 */
public interface DisputeRepository {

    record HistoricalDecision(long operatorId, Instant decidedAt, ArbitrationFavor favor, String bizNo,
                              long runnerNet, long commission, long refund) {}

    Optional<HistoricalDecision> findHistoricalDecision(Errand task);

    /** @return false 表示该任务已有争议单（唯一键冲突），调用方按幂等处理。 */
    boolean insertCase(DisputeCase disputeCase);

    Optional<DisputeCase> findByErrandId(long errandId);

    Optional<DisputeCase> findById(long disputeId);

    /** status 为 null 时返回最近全部。 */
    List<DisputeCase> findRecent(DisputeCase.Status status, int limit);

    /** 状态 CAS：只有当前状态等于 expectedFrom 才更新。 */
    boolean updateStatus(long disputeId, DisputeCase.Status expectedFrom, DisputeCase.Status to);

    /** 裁决后收敛为 RESOLVED（幂等：已 RESOLVED 时返回 false）。 */
    boolean resolve(long disputeId);

    void insertEvidence(DisputeEvidence evidence);

    List<DisputeEvidence> findEvidenceByDispute(long disputeId);

    /** @return false 表示该争议已有裁决记录（唯一键冲突）。 */
    boolean insertArbitrationRecord(ArbitrationRecord record);

    Optional<ArbitrationRecord> findArbitrationByDispute(long disputeId);

    Optional<ArbitrationRecord> findArbitrationByErrand(long errandId);

    /**
     * 文件是否被某条争议证据引用；返回对应任务 id。
     * 用于文件下载的“交易双方”授权（FileService）。
     */
    Optional<Long> findEvidenceErrandIdByFileId(long fileId);
}
