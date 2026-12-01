package com.peergrab.migration;

import org.flywaydb.core.Flyway;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;

/** One-shot schema owner: no Web, business services, schedulers, Redis or MQ clients. */
@ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
public class SchemaMigration {
    @org.springframework.context.annotation.Bean
    public org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy serializedMigration(
            javax.sql.DataSource dataSource) {
        return flyway -> {
            // Serialize even first-time history-table creation across deployment hosts.
            try (var connection = dataSource.getConnection();
                 var acquire = connection.prepareStatement("SELECT GET_LOCK('peergrab-schema-migration', 120)");
                 var release = connection.prepareStatement("SELECT RELEASE_LOCK('peergrab-schema-migration')")) {
                acquire.setQueryTimeout(125);
                try (var result = acquire.executeQuery()) {
                    if (!result.next() || result.getInt(1) != 1) {
                        throw new IllegalStateException("Another schema migration did not finish within 120 seconds");
                    }
                }
                try { flyway.migrate(); } finally { release.execute(); }
            } catch (java.sql.SQLException failure) {
                throw new IllegalStateException("Schema migration coordination failed", failure);
            }
        };
    }
    public static void run(String[] args) {
        SpringApplication application = new SpringApplication(SchemaMigration.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setDefaultProperties(java.util.Map.of("spring.flyway.enabled", "true"));
        try (var context = application.run(args)) {
            // Fail if an operator accidentally disabled migrations in the one-shot process.
            context.getBean(Flyway.class).validate();
        }
    }
}
