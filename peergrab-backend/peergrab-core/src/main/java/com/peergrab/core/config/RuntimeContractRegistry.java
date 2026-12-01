package com.peergrab.core.config;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Compare and register under one database mutex so simultaneous incompatible starts cannot both win. */
public class RuntimeContractRegistry {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public RuntimeContractRegistry(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(5);
    }

    public void register(String id, String process, String fingerprint) {
        transaction.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT id FROM runtime_contract_mutex WHERE id = 1 FOR UPDATE", Integer.class);
            jdbc.update("DELETE FROM runtime_contract_member WHERE expires_at <= CURRENT_TIMESTAMP(3)");
            var conflicts = jdbc.queryForList("""
                    SELECT process_name FROM runtime_contract_member
                     WHERE fingerprint <> ? AND instance_id <> ? LIMIT 1
                    """, String.class, fingerprint, id);
            if (!conflicts.isEmpty()) {
                throw new IllegalStateException("Shared business contract differs from live process "
                        + conflicts.getFirst() + "; coordinate configuration/version rollout");
            }
            jdbc.update("""
                    INSERT INTO runtime_contract_member(instance_id, process_name, fingerprint, expires_at)
                    VALUES (?, ?, ?, TIMESTAMPADD(SECOND, 90, CURRENT_TIMESTAMP(3)))
                    ON DUPLICATE KEY UPDATE fingerprint=VALUES(fingerprint), expires_at=VALUES(expires_at)
                    """, id, process, fingerprint);
        });
    }

    public void unregister(String id) {
        jdbc.update("DELETE FROM runtime_contract_member WHERE instance_id = ?", id);
    }
}
