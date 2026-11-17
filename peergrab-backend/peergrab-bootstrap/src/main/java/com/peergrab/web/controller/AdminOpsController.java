package com.peergrab.web.controller;

import com.peergrab.core.service.security.ActorRolePolicy;
import com.peergrab.core.repository.ops.AdminAuditRepository;
import com.peergrab.web.auth.CurrentUser;
import com.peergrab.shared.Result;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理员运维只读端点：对账差异与 Outbox 状态。
 *
 * <p>前端管理台用它们展示“资金/消息是否健康”，不提供写操作；对账修复仍走
 * 独立的运维脚本或后续的 AdminOps 写端点。所有查询默认限量，避免把大表扫到前端。</p>
 */
@RestController
@RequestMapping("/api/admin")
public class AdminOpsController {

    private final JdbcTemplate jdbc;
    private final ActorRolePolicy rolePolicy;
    private final AdminAuditRepository adminAudit;

    public AdminOpsController(JdbcTemplate jdbc, ActorRolePolicy rolePolicy, AdminAuditRepository adminAudit) {
        this.jdbc = jdbc;
        this.rolePolicy = rolePolicy;
        this.adminAudit = adminAudit;
    }

    @GetMapping("/recon-diffs")
    public Result<Map<String, Object>> reconDiffs(
            @RequestParam(defaultValue = "50") int size) {
        rolePolicy.requireAdmin(CurrentUser.get());
        int limit = Math.min(Math.max(1, size), 200);
        List<Map<String, Object>> items = jdbc.query("""
                SELECT id, check_type, subject, expected, actual, detail, created_at
                  FROM recon_diff
                 ORDER BY id DESC
                 LIMIT ?
                """, (rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", String.valueOf(rs.getLong("id")));
                    row.put("bizType", rs.getString("check_type"));
                    row.put("bizNo", rs.getString("subject"));
                    long expected = rs.getLong("expected");
                    long actual = rs.getLong("actual");
                    row.put("expectedCents", String.valueOf(expected));
                    row.put("actualCents", String.valueOf(actual));
                    row.put("diffCents", String.valueOf(expected - actual));
                    row.put("status", "OPEN");
                    row.put("detail", rs.getString("detail"));
                    row.put("createdAt", rs.getString("created_at"));
                    return row;
                }, limit);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("nextCursor", "");
        return Result.ok(data);
    }

    @GetMapping("/outbox")
    public Result<Map<String, Object>> outbox() {
        rolePolicy.requireAdmin(CurrentUser.get());
        Map<String, Object> data = new LinkedHashMap<>();
        long localTotal = count("SELECT COUNT(*) FROM local_message");
        long localPending = count("SELECT COUNT(*) FROM local_message WHERE status = 'PENDING'");
        long localSent = count("SELECT COUNT(*) FROM local_message WHERE status = 'SENT'");
        long localDead = count("SELECT COUNT(*) FROM local_message WHERE status = 'DEAD'");
        long fundTotal = count("SELECT COUNT(*) FROM fund_event_outbox");
        long fundPending = count("SELECT COUNT(*) FROM fund_event_outbox WHERE status = 'PENDING'");
        long fundSent = count("SELECT COUNT(*) FROM fund_event_outbox WHERE status = 'SENT'");
        long fundDead = count("SELECT COUNT(*) FROM fund_event_outbox WHERE status = 'DEAD'");
        data.put("total", localTotal + fundTotal);
        data.put("pending", localPending + fundPending);
        data.put("sent", localSent + fundSent);
        data.put("dead", localDead + fundDead);
        data.put("oldestPendingSeconds", oldestPendingSeconds());
        List<Map<String, Object>> byTopic = new ArrayList<>();
        byTopic.addAll(pendingByTopic("SELECT topic, COUNT(*) AS c FROM local_message "
                + "WHERE status = 'PENDING' GROUP BY topic"));
        long fundTopicPending = count("SELECT COUNT(*) FROM fund_event_outbox WHERE status = 'PENDING'");
        Map<String, Object> fundTopic = new LinkedHashMap<>();
        fundTopic.put("topic", "fund-event");
        fundTopic.put("pending", fundTopicPending);
        byTopic.add(fundTopic);
        data.put("byTopic", byTopic);
        return Result.ok(data);
    }

    @GetMapping("/audit")
    public Result<Map<String, Object>> audit(@RequestParam(defaultValue = "50") int size) {
        rolePolicy.requireAdmin(CurrentUser.get());
        List<Map<String, Object>> items = adminAudit.recent(size).stream()
                .map(entry -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", String.valueOf(entry.id()));
                    row.put("adminId", String.valueOf(entry.adminId()));
                    row.put("action", entry.action());
                    row.put("targetType", entry.targetType());
                    row.put("targetId", String.valueOf(entry.targetId()));
                    row.put("detail", entry.detailJson());
                    row.put("createdAt", entry.createdAt() == null ? null : entry.createdAt().toString());
                    return row;
                })
                .toList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("nextCursor", "");
        return Result.ok(data);
    }

    private long count(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0L : value;
    }

    private long oldestPendingSeconds() {
        Long seconds = jdbc.queryForObject("""
                SELECT COALESCE(TIMESTAMPDIFF(SECOND, MIN(created_at), NOW()), 0)
                  FROM (
                    SELECT created_at FROM local_message WHERE status = 'PENDING'
                    UNION ALL
                    SELECT created_at FROM fund_event_outbox WHERE status = 'PENDING'
                  ) pending
                """, Long.class);
        return seconds == null ? 0L : Math.max(0L, seconds);
    }

    private List<Map<String, Object>> pendingByTopic(String sql) {
        return jdbc.query(sql, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("topic", rs.getString("topic"));
            row.put("pending", rs.getLong("c"));
            return row;
        });
    }
}
