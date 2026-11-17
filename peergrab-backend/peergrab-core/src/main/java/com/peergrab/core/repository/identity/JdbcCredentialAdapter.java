package com.peergrab.core.repository.identity;

import com.peergrab.core.repository.identity.CredentialRepository;

import com.peergrab.core.model.identity.Credential;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** 登录凭证 JDBC 实现：只读写 BCrypt 哈希。 */
@Repository
public class JdbcCredentialAdapter implements CredentialRepository {

    private final JdbcTemplate jdbc;

    public JdbcCredentialAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Credential> find(long userId) {
        List<Credential> rows = jdbc.query(
                "SELECT user_id, password_hash FROM user_credential WHERE user_id = ?",
                (rs, rowNum) -> new Credential(rs.getLong("user_id"), rs.getString("password_hash")),
                userId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public void upsert(long userId, String passwordHash) {
        jdbc.update("""
                INSERT INTO user_credential (user_id, password_hash) VALUES (?, ?)
                ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash), updated_at = NOW(3)
                """, userId, passwordHash);
    }
}
