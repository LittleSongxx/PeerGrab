package com.peergrab.worker;

import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import java.time.Duration;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class WorkerCoordinationTest {
    @Test void separateProvidersExcludeEachOtherAndRecoverAnExpiredOwner() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + java.util.UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE worker_job_lock(name VARCHAR(64) PRIMARY KEY, lock_until TIMESTAMP(3),"
                + " locked_at TIMESTAMP(3), locked_by VARCHAR(255))");
        var a = provider(jdbc); var b = provider(new JdbcTemplate(ds));
        var lock = new LockConfiguration(Instant.now(), "ranking-rebuild", Duration.ofMinutes(1), Duration.ZERO);
        var held = a.lock(lock);
        assertTrue(held.isPresent());
        assertTrue(b.lock(lock).isEmpty());
        // Simulate a crashed JVM: no unlock; database-clock lease expiry permits recovery.
        jdbc.update("UPDATE worker_job_lock SET lock_until=TIMESTAMP '2000-01-01 00:00:00'");
        var recovered = b.lock(lock);
        assertTrue(recovered.isPresent());
        recovered.orElseThrow().unlock();
    }

    private JdbcTemplateLockProvider provider(JdbcTemplate jdbc) {
        return new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(jdbc).withTableName("worker_job_lock").usingDbTime().build());
    }

    @Test void maintenanceRoleCanBeDisabledWithoutDisablingCriticalWork() {
        new ApplicationContextRunner().withUserConfiguration(Roles.class)
                .withPropertyValues("peergrab.worker.roles.maintenance=false")
                .run(context -> {
                    assertTrue(context.containsBean("criticalFixture"));
                    assertFalse(context.containsBean("maintenanceFixture"));
                });
    }
    @Configuration(proxyBeanMethods=false)
    @Import({CriticalFixture.class,MaintenanceFixture.class}) static class Roles {}
    @org.springframework.stereotype.Component("criticalFixture")
    @WorkerRole("critical") static class CriticalFixture {}
    @org.springframework.stereotype.Component("maintenanceFixture")
    @WorkerRole("maintenance") static class MaintenanceFixture {}
}
