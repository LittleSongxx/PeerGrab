package com.peergrab.core.config;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class RuntimeContractRegistryTest {
    private record Fixture(JdbcTemplate jdbc, RuntimeContractRegistry one, RuntimeContractRegistry two) {}
    private Fixture database() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + java.util.UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE runtime_contract_mutex(id INT PRIMARY KEY)");
        jdbc.execute("INSERT INTO runtime_contract_mutex VALUES(1)");
        jdbc.execute("CREATE TABLE runtime_contract_member(instance_id VARCHAR(64) PRIMARY KEY,"
                + " process_name VARCHAR(64), fingerprint VARCHAR(64), expires_at TIMESTAMP(3))");
        var tx = new DataSourceTransactionManager(ds);
        return new Fixture(jdbc, new RuntimeContractRegistry(jdbc, tx), new RuntimeContractRegistry(jdbc, tx));
    }

    @Test void concurrentIncompatibleStartsHaveOnlyOneWinner() throws Exception {
        var f = database();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            Callable<Boolean> first = () -> { start.await(); return attempt(f.one, "api", "contract-a"); };
            Callable<Boolean> second = () -> { start.await(); return attempt(f.two, "worker", "contract-b"); };
            var a = executor.submit(first); var b = executor.submit(second); start.countDown();
            assertNotEquals(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS));
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM runtime_contract_member", Integer.class));
        }
    }

    @Test void matchingInstancesRenewButExpiredOldContractCannotRejoin() {
        var f=database();
        f.one.register("api", "api", "v1"); f.two.register("worker", "worker", "v1");
        f.one.register("api", "api", "v1");
        assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM runtime_contract_member", Integer.class));
        f.jdbc.update("UPDATE runtime_contract_member SET expires_at = TIMESTAMP '2000-01-01 00:00:00'");
        f.two.register("replacement", "worker", "v2");
        assertThrows(IllegalStateException.class, () -> f.one.register("api", "api", "v1"));
        f.two.unregister("replacement");
        f.one.register("api", "api", "v1");
    }

    private boolean attempt(RuntimeContractRegistry registry, String id, String hash) {
        try { registry.register(id, id, hash); return true; }
        catch (IllegalStateException expectedConflict) { return false; }
    }
}
