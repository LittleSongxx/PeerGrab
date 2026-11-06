package com.peergrab.it;

import org.flywaydb.core.Flyway;

/**
 * 集成测试自举 schema。
 *
 * <p>全量套件里其他 IT 先跑会“顺带”建表，单独运行 GrabConcurrencyIT 等类时
 * 却可能连 bench_run 都没有；这里在所有 IT 探测中间件后显式执行 Flyway，
 * 让每个 IT 类都能独立运行。Flyway 幂等：已有 V1–V9 history 时只做校验。
 */
final class ItDatabase {

    private ItDatabase() {
    }

    static void ensureSchema() {
        String host = System.getenv().getOrDefault("PEERGRAB_TEST_DB_HOST", "127.0.0.1");
        String port = System.getenv().getOrDefault("PEERGRAB_TEST_DB_PORT", "3307");
        String name = System.getenv().getOrDefault("PEERGRAB_TEST_DB_NAME", "peer_grab");
        String password = System.getenv().getOrDefault("PEERGRAB_TEST_DB_PASSWORD", "peergrab123456");
        String url = "jdbc:mysql://" + host + ":" + port + "/" + name
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";
        Flyway.configure()
                .dataSource(url, "root", password)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .validateOnMigrate(true)
                .load()
                .migrate();
    }
}
