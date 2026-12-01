package com.peergrab.core.repository.ops;

import com.peergrab.core.repository.ops.AdminAuditRepository;
import java.sql.Timestamp;

import com.peergrab.shared.SnowflakeIdGenerator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class JdbcAdminAuditAdapter implements AdminAuditRepository {

    private final JdbcTemplate jdbc;
    private final SnowflakeIdGenerator ids;

    public JdbcAdminAuditAdapter(JdbcTemplate jdbc, SnowflakeIdGenerator ids) {
        this.jdbc = jdbc;
        this.ids = ids;
    }

    @Override
    public void record(long adminId, String action, String targetType, long targetId, String detailJson) {
        jdbc.update("""
                INSERT INTO admin_audit_log(id, admin_id, action, target_type, target_id, detail)
                VALUES (?, ?, ?, ?, ?, ?)
                """, ids.nextId(), adminId, action, targetType, targetId, detailJson);
    }

    @Override
    public List<Entry> recent(int limit) {
        int safe = Math.min(Math.max(limit, 1), 100);
        return jdbc.query("""
                SELECT id, admin_id, action, target_type, target_id, detail, created_at
                  FROM admin_audit_log
                 ORDER BY created_at DESC, id DESC
                 LIMIT ?
                """, (rs, rowNum) -> new Entry(
                rs.getLong("id"), rs.getLong("admin_id"), rs.getString("action"),
                rs.getString("target_type"), rs.getLong("target_id"), rs.getString("detail"),
                rs.getTimestamp("created_at").toInstant()), safe);
    }
}
