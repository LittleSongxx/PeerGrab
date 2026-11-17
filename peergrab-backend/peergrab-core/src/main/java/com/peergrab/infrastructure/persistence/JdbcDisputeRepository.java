package com.peergrab.infrastructure.persistence;

import com.peergrab.domain.dispute.model.ArbitrationRecord;
import com.peergrab.domain.dispute.model.DisputeCase;
import com.peergrab.domain.dispute.model.DisputeEvidence;
import com.peergrab.domain.dispute.ports.DisputeRepository;
import com.peergrab.domain.errand.model.ArbitrationFavor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

/**
 * 争议/证据/裁决记录仓储（V3 dispute 表）。
 *
 * <p>幂等由唯一键终裁：dispute_case.uk_dispute_errand、arbitration_record.uk_arbitration_dispute
 * 与 uk_arbitration_biz；写入冲突返回 false，不抛异常、不先查后插。</p>
 */
@Repository
public class JdbcDisputeRepository implements DisputeRepository {

    private static final RowMapper<DisputeCase> CASE_MAPPER = (rs, rowNum) -> new DisputeCase(
            rs.getLong("id"),
            rs.getLong("errand_id"),
            rs.getLong("campus_id"),
            rs.getLong("opened_by"),
            rs.getString("reason"),
            DisputeCase.Status.valueOf(rs.getString("status")),
            toInstant(rs.getTimestamp("created_at")),
            toInstant(rs.getTimestamp("updated_at")));

    private static final RowMapper<DisputeEvidence> EVIDENCE_MAPPER = (rs, rowNum) -> new DisputeEvidence(
            rs.getLong("id"),
            rs.getLong("dispute_id"),
            rs.getLong("uploader_id"),
            DisputeEvidence.Side.valueOf(rs.getString("side")),
            rs.getObject("file_id") == null ? null : rs.getLong("file_id"),
            rs.getString("content"),
            toInstant(rs.getTimestamp("created_at")));

    private static final RowMapper<ArbitrationRecord> ARBITRATION_MAPPER = (rs, rowNum) -> new ArbitrationRecord(
            rs.getLong("id"),
            rs.getLong("dispute_id"),
            rs.getLong("errand_id"),
            rs.getLong("arbitrator_id"),
            ArbitrationFavor.valueOf(rs.getString("favor")),
            rs.getLong("runner_gross_cents"),
            rs.getLong("runner_net_cents"),
            rs.getLong("commission_cents"),
            rs.getLong("publisher_refund_cents"),
            rs.getString("reason"),
            rs.getString("biz_no"),
            toInstant(rs.getTimestamp("created_at")));

    private final JdbcTemplate jdbc;

    public JdbcDisputeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean insertCase(DisputeCase disputeCase) {
        try {
            jdbc.update("""
                    INSERT INTO dispute_case (id, errand_id, campus_id, opened_by, reason, status)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    disputeCase.id(), disputeCase.errandId(), disputeCase.campusId(),
                    disputeCase.openedBy(), disputeCase.reason(), disputeCase.status().name());
            return true;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }

    @Override
    public Optional<DisputeCase> findByErrandId(long errandId) {
        return jdbc.query("""
                SELECT * FROM dispute_case WHERE errand_id = ? LIMIT 1
                """, CASE_MAPPER, errandId).stream().findFirst();
    }

    @Override
    public Optional<DisputeCase> findById(long disputeId) {
        return jdbc.query("""
                SELECT * FROM dispute_case WHERE id = ? LIMIT 1
                """, CASE_MAPPER, disputeId).stream().findFirst();
    }

    @Override
    public List<DisputeCase> findRecent(DisputeCase.Status status, int limit) {
        if (status == null) {
            return jdbc.query("""
                    SELECT * FROM dispute_case
                     ORDER BY created_at DESC, id DESC
                     LIMIT ?
                    """, CASE_MAPPER, limit);
        }
        return jdbc.query("""
                SELECT * FROM dispute_case
                 WHERE status = ?
                 ORDER BY created_at DESC, id DESC
                 LIMIT ?
                """, CASE_MAPPER, status.name(), limit);
    }

    @Override
    public boolean updateStatus(long disputeId, DisputeCase.Status expectedFrom, DisputeCase.Status to) {
        return jdbc.update("""
                UPDATE dispute_case
                   SET status = ?
                 WHERE id = ? AND status = ?
                """, to.name(), disputeId, expectedFrom.name()) > 0;
    }

    @Override
    public boolean resolve(long disputeId) {
        return jdbc.update("""
                UPDATE dispute_case
                   SET status = 'RESOLVED'
                 WHERE id = ? AND status <> 'RESOLVED'
                """, disputeId) > 0;
    }

    @Override
    public void insertEvidence(DisputeEvidence evidence) {
        jdbc.update("""
                INSERT INTO dispute_evidence (id, dispute_id, uploader_id, side, file_id, content)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                evidence.id(), evidence.disputeId(), evidence.uploaderId(),
                evidence.side().name(), evidence.fileId(), evidence.content());
    }

    @Override
    public List<DisputeEvidence> findEvidenceByDispute(long disputeId) {
        return jdbc.query("""
                SELECT * FROM dispute_evidence
                 WHERE dispute_id = ?
                 ORDER BY id
                """, EVIDENCE_MAPPER, disputeId);
    }

    @Override
    public boolean insertArbitrationRecord(ArbitrationRecord record) {
        try {
            jdbc.update("""
                    INSERT INTO arbitration_record
                        (id, dispute_id, errand_id, arbitrator_id, favor,
                         runner_gross_cents, runner_net_cents, commission_cents,
                         publisher_refund_cents, reason, biz_no)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    record.id(), record.disputeId(), record.errandId(), record.arbitratorId(),
                    record.favor().name(), record.runnerGrossCents(), record.runnerNetCents(),
                    record.commissionCents(), record.publisherRefundCents(),
                    record.reason(), record.bizNo());
            return true;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }

    @Override
    public Optional<ArbitrationRecord> findArbitrationByDispute(long disputeId) {
        return jdbc.query("""
                SELECT * FROM arbitration_record WHERE dispute_id = ? LIMIT 1
                """, ARBITRATION_MAPPER, disputeId).stream().findFirst();
    }

    @Override
    public Optional<ArbitrationRecord> findArbitrationByErrand(long errandId) {
        return jdbc.query("""
                SELECT * FROM arbitration_record
                 WHERE errand_id = ?
                 ORDER BY id DESC
                 LIMIT 1
                """, ARBITRATION_MAPPER, errandId).stream().findFirst();
    }

    @Override
    public Optional<Long> findEvidenceErrandIdByFileId(long fileId) {
        return jdbc.query("""
                SELECT dc.errand_id
                  FROM dispute_evidence de
                  JOIN dispute_case dc ON dc.id = de.dispute_id
                 WHERE de.file_id = ?
                 ORDER BY de.id DESC
                 LIMIT 1
                """,
                (rs, rowNum) -> rs.getLong(1), fileId).stream().findFirst();
    }

    private static java.time.Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
