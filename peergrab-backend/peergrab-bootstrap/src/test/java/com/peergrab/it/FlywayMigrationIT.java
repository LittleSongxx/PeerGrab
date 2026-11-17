package com.peergrab.it;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Flyway 迁移契约：V1 基线 + V2–V10 增量必须可重复启动，且关键 seed 存在。
 *
 * <p>这个测试不验证业务行为，只守住“schema 版本化”这条工程基线：
 * 新环境/旧卷升级后，身份、计价、支付、候选、归档等表必须已就位。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class FlywayMigrationIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void flywayHistoryAndFeatureSchemaArePresent() {
        Integer applied = jdbc.queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history
                 WHERE success = 1 AND version IS NOT NULL
                """, Integer.class);
        assertTrue(applied != null && applied >= 10, "expected at least V1..V10, got " + applied);

        Integer latest = jdbc.queryForObject("""
                SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history WHERE success = 1
                """, Integer.class);
        assertEquals(10, latest, "latest applied migration must be V10");

        Integer tables = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                 WHERE table_schema = DATABASE()
                """, Integer.class);
        assertTrue(tables != null && tables >= 41, "expected >= 41 tables, got " + tables);

        Integer users = jdbc.queryForObject("SELECT COUNT(*) FROM app_user", Integer.class);
        assertTrue(users != null && users >= 5, "expected demo users plus any test registrations, got " + users);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE username = 'admin9002'", Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM user_role WHERE user_id = 9002 AND role = 'ADMIN'
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                 WHERE table_schema = DATABASE() AND table_name = 'grab_request'
                """, Integer.class), "grab_request must exist for /grab-v2 and recovery job");
        assertEquals(6, jdbc.queryForObject("SELECT COUNT(*) FROM campus_building", Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM wallet_account WHERE owner_type = 'PLATFORM' AND owner_id = 0
                """, Integer.class));
    }
}
