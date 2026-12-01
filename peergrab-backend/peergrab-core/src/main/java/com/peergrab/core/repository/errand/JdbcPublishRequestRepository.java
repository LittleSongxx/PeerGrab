package com.peergrab.core.repository.errand;

import com.peergrab.core.repository.errand.PublishRequestRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

@Repository
public class JdbcPublishRequestRepository implements PublishRequestRepository {

    private final JdbcTemplate jdbc;

    public JdbcPublishRequestRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Claim> find(long publisherId, String requestId) {
        return jdbc.query("""
                SELECT payload_hash, errand_id, quote_snapshot
                  FROM publish_request WHERE publisher_id = ? AND request_id = ?
                """, (rs, rowNum) -> readClaim(rs), publisherId, requestId).stream().findFirst();
    }

    @Override
    public Claim claimAndLock(long publisherId, String requestId, String payloadHash) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("publish claim requires an active transaction");
        }
        // The unique (publisher_id, request_id) index serializes concurrent submissions.
        // A competing INSERT waits for the first transaction to commit or roll back.
        jdbc.update("""
                INSERT INTO publish_request (publisher_id, request_id, payload_hash)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE publisher_id = publisher_id
                """, publisherId, requestId, payloadHash);
        return jdbc.queryForObject("""
                SELECT payload_hash, errand_id, quote_snapshot
                  FROM publish_request
                 WHERE publisher_id = ? AND request_id = ?
                FOR UPDATE
                """, (rs, rowNum) -> readClaim(rs), publisherId, requestId);
    }

    private static Claim readClaim(ResultSet rs) throws SQLException {
        long errandId = rs.getLong("errand_id");
        Long storedId = rs.wasNull() ? null : errandId;
        return new Claim(rs.getString("payload_hash"), storedId, rs.getString("quote_snapshot"));
    }

    @Override
    public int complete(long publisherId, String requestId, long errandId, String quoteSnapshotJson) {
        return jdbc.update("""
                UPDATE publish_request SET errand_id = ?, quote_snapshot = ?
                 WHERE publisher_id = ? AND request_id = ? AND errand_id IS NULL
                """, errandId, quoteSnapshotJson, publisherId, requestId);
    }
}
