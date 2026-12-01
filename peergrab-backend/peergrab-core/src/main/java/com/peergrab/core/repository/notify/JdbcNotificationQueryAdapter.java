package com.peergrab.core.repository.notify;

import com.peergrab.core.model.notify.NotificationView;

import com.peergrab.core.repository.notify.NotificationQueryRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class JdbcNotificationQueryAdapter implements NotificationQueryRepository {

    private final JdbcTemplate jdbc;

    public JdbcNotificationQueryAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<NotificationView> list(long userId, int page, int size) {
        return jdbc.query("""
                SELECT id, errand_id, type, content, created_at, read_flag
                  FROM notification
                 WHERE user_id = ?
                 ORDER BY created_at DESC, id DESC
                 LIMIT ? OFFSET ?
                """, (rs, n) -> new NotificationView(
                        rs.getLong("id"), rs.getLong("errand_id"), rs.getString("type"),
                        rs.getString("content"), rs.getTimestamp("created_at").toInstant(),
                        rs.getBoolean("read_flag")),
                userId, size, (long) page * size);
    }

    @Override
    public int unreadCount(long userId) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notification WHERE user_id = ? AND read_flag = 0",
                Integer.class, userId);
        return n == null ? 0 : n;
    }
}
