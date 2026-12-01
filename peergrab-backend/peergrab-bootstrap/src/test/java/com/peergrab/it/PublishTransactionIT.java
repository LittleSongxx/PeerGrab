package com.peergrab.it;

import com.peergrab.core.service.trade.*;

import com.peergrab.core.integration.cache.*;
import com.peergrab.core.integration.grab.GrabSlotStore;
import com.peergrab.core.model.errand.*;
import com.peergrab.core.repository.errand.*;
import com.peergrab.core.repository.pricing.*;
import com.peergrab.core.repository.wallet.*;
import com.peergrab.core.service.pricing.ErrandPricingService;
import com.peergrab.core.service.security.ActorRolePolicy;
import com.peergrab.shared.*;
import com.zaxxer.hikari.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Regression coverage with real MySQL repositories and transaction cleanup; isolated test DB only. */
@EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class PublishTransactionIT {
    private static final SnowflakeIdGenerator IDS = new SnowflakeIdGenerator(27);
    private static final AtomicLong USERS = new AtomicLong(81_000_000L);
    private static String url;
    private static String password;
    private HikariDataSource pool;
    private DriverManagerDataSource raw;
    private JdbcTemplate jdbc;
    private SimpleMeterRegistry metrics;
    private JdbcErrandRepository errands;
    private JdbcPublishRequestRepository requests;
    private JdbcWalletRepository wallets;
    private ErrandPricingService pricing;
    private ErrandCache cache;
    private GrabSlotStore slots;
    private SnowflakeIdGenerator ids;
    private PublishErrandService publish;
    private long publisher;
    private long other;

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
        String host = System.getenv().getOrDefault("PEERGRAB_TEST_DB_HOST", "127.0.0.1");
        String port = System.getenv().getOrDefault("PEERGRAB_TEST_DB_PORT", "3307");
        String database = System.getenv().getOrDefault("PEERGRAB_TEST_DB_NAME", "peer_grab");
        url = "jdbc:mysql://" + host + ":" + port + "/" + database
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";
        password = System.getenv().getOrDefault("PEERGRAB_TEST_DB_PASSWORD", "peergrab123456");
    }

    @BeforeEach
    void setUp() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername("root");
        config.setPassword(password);
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(3000);
        config.setConnectionInitSql("SET SESSION innodb_lock_wait_timeout=8");
        pool = new HikariDataSource(config);
        raw = new DriverManagerDataSource(url, "root", password);
        jdbc = new JdbcTemplate(pool);
        metrics = new SimpleMeterRegistry();
        ids = IDS;
        errands = new JdbcErrandRepository(jdbc, 300, 86400);
        requests = spy(new JdbcPublishRequestRepository(jdbc));
        wallets = spy(new JdbcWalletRepository(jdbc, metrics, ids));
        // TTL=0 models rules after their ordinary process-local cache has refreshed.
        pricing = spy(new ErrandPricingService(new CampusBuildingRepository(jdbc, 0),
                new CachingPricingRuleAdapter(new JdbcPricingRuleRepository(jdbc), 0)));
        cache = mock(ErrandCache.class);
        slots = mock(GrabSlotStore.class);
        when(cache.registerExisting(anyLong())).thenReturn(true);
        jdbc.update("UPDATE pricing_rule SET active=1, base_fee_cents=200 WHERE id=5201");
        jdbc.update("UPDATE campus_building SET active=1 WHERE id IN (5101,5102)");
        publisher = USERS.getAndAdd(2);
        other = publisher + 1;
        jdbc.update("INSERT INTO wallet_account (id,owner_id,owner_type,available,frozen,version)"
                + " VALUES (?,?,'USER',100000,0,0),(?,?,'USER',100000,0,0)",
                publisher, publisher, other, other);
        publish = service(5);
    }

    private PublishErrandService service(int timeoutSeconds) {
        return new PublishErrandService(errands, requests, wallets, slots, ids, cache,
                new CacheEvictSupport(cache, mock(CacheEvictionScheduler.class), 500, false),
                pricing, mock(ActorRolePolicy.class), new DataSourceTransactionManager(pool),
                new PublishPhaseMetrics(metrics), timeoutSeconds);
    }

    @AfterEach
    void tearDown() {
        try {
            JdbcTemplate admin = new JdbcTemplate(raw);
            admin.update("UPDATE pricing_rule SET active=1,base_fee_cents=200 WHERE id=5201");
            admin.update("UPDATE campus_building SET active=1 WHERE id IN (5101,5102)");
        } finally {
            pool.close();
            metrics.close();
        }
    }

    private PublishErrandService.Command quoted(String key) {
        return new PublishErrandService.Command(1, publisher, ErrandType.DELIVERY,
                "verification quoted publish", 9999, 1, key, 5101L, 5102L, 1, 1);
    }

    private PublishErrandService.Command legacy(long user, String key) {
        return new PublishErrandService.Command(1, user, ErrandType.DELIVERY,
                "verification legacy publish", 100, 1, key);
    }

    private long balance(long user) {
        return jdbc.queryForObject(
                "SELECT available FROM wallet_account WHERE owner_id=? AND owner_type='USER'",
                Long.class, user);
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    @Test
    void completedRequestReplaysOriginalQuoteAfterRuleIsDisabled() {
        var command = quoted("rule-disabled");
        var first = publish.publish(command);
        assertEquals(300, first.frozenCents());
        jdbc.update("UPDATE pricing_rule SET active=0 WHERE id=5201");
        var replay = publish.publish(command);
        assertEquals(first, replay);
        assertEquals(99700, balance(publisher));
        assertEquals(1, count("SELECT COUNT(*) FROM errand WHERE publisher_id=?", publisher));
        System.out.println("VERIFY rule_disabled: retry_success=true, original_quote_preserved=true"
                + ", wallet_charged_only_once=true");
    }

    @Test
    void completedRequestReplaysOriginalQuoteAfterBuildingIsDisabled() {
        var command = quoted("building-disabled");
        var first = publish.publish(command);
        jdbc.update("UPDATE campus_building SET active=0,name='renamed building' WHERE id=5101");
        try {
            var replay = publish.publish(command);
            assertEquals(first, replay);
            assertEquals(99700, balance(publisher));
            System.out.println("VERIFY building_disabled: retry_success=true"
                    + ", original_building_and_quote_snapshot_preserved=true");
        } finally {
            jdbc.update("UPDATE campus_building SET name=? WHERE id=5101",
                    first.quote().pickupBuilding().name());
        }
    }

    @Test
    void completedRequestKeepsConsistentAmountsAfterPriceChanges() {
        var command = quoted("price-changed");
        var first = publish.publish(command);
        jdbc.update("UPDATE pricing_rule SET base_fee_cents=900 WHERE id=5201");
        var replay = publish.publish(command);
        assertEquals(first, replay);
        assertEquals(300, replay.frozenCents());
        assertEquals(300, replay.quote().quote().feeCents());
        assertEquals(300, jdbc.queryForObject(
                "SELECT quoted_fee_cents FROM errand WHERE id=?", Long.class, first.errandId()));
        assertEquals(99700, balance(publisher));
        System.out.println("VERIFY price_changed: original_charge=300, replay_charge=300"
                + ", replay_quote=300, extra_charge=false");
    }

    @Test
    void failureAfterAllFinancialWritesRollsBackEverythingAndAllowsRetry() {
        AtomicLong attemptedId = new AtomicLong();
        doAnswer(invocation -> {
            long id = invocation.getArgument(2);
            attemptedId.set(id);
            assertEquals(99900, balance(publisher));
            assertEquals(2, count("SELECT COUNT(*) FROM wallet_ledger WHERE ref_id=?", id));
            assertEquals(1, count("SELECT COUNT(*) FROM escrow_order WHERE errand_id=?", id));
            assertEquals("PUBLISHED", jdbc.queryForObject(
                    "SELECT status FROM errand WHERE id=?", String.class, id));
            throw new IllegalStateException("injected failure after all financial writes");
        }).when(requests).complete(eq(publisher), anyString(), anyLong(), nullable(String.class));
        var command = legacy(publisher, "late-rollback");
        assertThrows(IllegalStateException.class, () -> publish.publish(command));
        long id = attemptedId.get();
        assertTrue(id > 0);
        assertEquals(100000, balance(publisher));
        assertEquals(0, count("SELECT COUNT(*) FROM errand WHERE id=?", id));
        assertEquals(0, count("SELECT COUNT(*) FROM escrow_order WHERE errand_id=?", id));
        assertEquals(0, count("SELECT COUNT(*) FROM wallet_ledger WHERE ref_id=?", id));
        assertEquals(0, count("SELECT COUNT(*) FROM wallet_account WHERE owner_id=?", id));
        assertEquals(0, count("SELECT COUNT(*) FROM errand_status_log WHERE errand_id=?", id));
        assertEquals(0, count("SELECT COUNT(*) FROM publish_request WHERE publisher_id=?", publisher));
        verifyNoInteractions(slots, cache);
        doCallRealMethod().when(requests).complete(eq(publisher), anyString(), anyLong(), nullable(String.class));
        publish.publish(command);
        assertEquals(99900, balance(publisher));
        System.out.println("VERIFY late_failure: balance_accounts_ledger_escrow_task_log_claim_rolled_back=true"
                + ", afterCommit_not_called=true, identical_retry_succeeds=true");
    }

    @Test
    void twelveDistinctConcurrentRequestsForOneWalletStayBalanced() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(6);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Long>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 12; i++) {
                final String key = "different-request-" + i;
                futures.add(executor.submit(() -> {
                    start.await();
                    return publish.publish(legacy(publisher, key)).errandId();
                }));
            }
            start.countDown();
            Set<Long> taskIds = new HashSet<>();
            for (Future<Long> future : futures) taskIds.add(future.get(20, TimeUnit.SECONDS));
            assertEquals(12, taskIds.size());
            assertEquals(98800, balance(publisher));
            assertEquals(12, count("SELECT COUNT(*) FROM errand WHERE publisher_id=?", publisher));
            assertEquals(12, count("SELECT COUNT(*) FROM escrow_order WHERE publisher_id=?", publisher));
            long totalEscrow = jdbc.queryForObject(
                    "SELECT SUM(amount) FROM escrow_order WHERE publisher_id=?", Long.class, publisher);
            assertEquals(1200, totalEscrow);
            System.out.println("VERIFY twelve_different_requests: published=12, total_charge=1200"
                    + ", total_escrow=1200, deadlocks=0");
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void slowPostCommitCacheWorkReleasesConnectionsAndPreservesReturnOrdering() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        when(cache.registerExisting(anyLong())).thenAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertFalse(TransactionSynchronizationManager.hasResource(pool));
            entered.countDown();
            if (!release.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("verification callback not released");
            }
            return true;
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);
        Future<?> first = executor.submit(() -> publish.publish(legacy(publisher, "slow-cache-one")));
        Future<?> second = executor.submit(() -> publish.publish(legacy(other, "slow-cache-two")));
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertEquals(2, count(
                    "SELECT COUNT(*) FROM errand WHERE publisher_id IN (?,?) AND status='PUBLISHED'",
                    publisher, other));
            // Successful publication still waits for Bloom registration; no new async gap.
            assertFalse(first.isDone());
            assertFalse(second.isDone());
            assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            long started = System.nanoTime();
            try (Connection connection = pool.getConnection()) {
                connection.setAutoCommit(false);
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET SESSION innodb_lock_wait_timeout=1");
                    try (ResultSet rows = statement.executeQuery(
                            "SELECT id FROM wallet_account WHERE id IN (" + publisher + "," + other
                                    + ") ORDER BY id FOR UPDATE")) {
                        assertTrue(rows.next());
                        assertTrue(rows.next());
                    }
                } finally {
                    connection.rollback();
                }
            }
            long borrowedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            assertEquals(2, metrics.get("peergrab.publish.phase").tag("stage", "db_transaction").timer().count());
            System.out.println("VERIFY slow_cache: committed_tasks=2, held_pool_connections=0_of_2"
                    + ", next_connection_and_wallet_locks_available_ms=" + borrowedMs
                    + ", success_waits_for_bloom=true");
        } finally {
            release.countDown();
            try {
                first.get(10, TimeUnit.SECONDS);
                second.get(10, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
            }
        }
        assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
    }

    @Test
    void oneSecondTransactionBudgetCancelsWalletLockWaitAndRollsBackClaim() throws Exception {
        publish = service(1);
        CountDownLatch lockAttempted = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (Thread.currentThread().getName().startsWith("verification-wallet-wait")) {
                lockAttempted.countDown();
            }
            return invocation.callRealMethod();
        }).when(wallets).lockAccountsInOrder(any(long[].class));
        ExecutorService executor = Executors.newSingleThreadExecutor(
                task -> new Thread(task, "verification-wallet-wait"));
        Future<?> blocked = null;
        long started = System.nanoTime();
        try (Connection blocker = raw.getConnection()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement statement = blocker.prepareStatement(
                    "SELECT id FROM wallet_account WHERE id=? FOR UPDATE")) {
                statement.setLong(1, publisher);
                try (ResultSet rows = statement.executeQuery()) {
                    assertTrue(rows.next());
                }
            }
            try {
                blocked = executor.submit(() -> publish.publish(legacy(publisher, "wallet-wait")));
                assertTrue(lockAttempted.await(5, TimeUnit.SECONDS));
                assertEquals(ErrandStatus.PUBLISHED,
                        publish.publish(legacy(other, "unrelated-wallet")).status());
                Future<?> waiting = blocked;
                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> waiting.get(4, TimeUnit.SECONDS));
                assertTrue(failure.getCause() instanceof QueryTimeoutException
                                || failure.getCause() instanceof TransactionTimedOutException,
                        "Expected transaction/query timeout: " + failure.getCause());
                assertEquals(100000, balance(publisher));
                assertEquals(0, count("SELECT COUNT(*) FROM publish_request WHERE publisher_id=?", publisher));
                assertEquals(0, count("SELECT COUNT(*) FROM errand WHERE publisher_id=?", publisher));
                assertEquals(1, metrics.get("peergrab.publish.transaction.timeouts").counter().count());
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                System.out.println("VERIFY wallet_wait: timeout_budget_seconds=1, elapsed_ms=" + elapsedMs
                        + ", claim_and_funds_rolled_back=true, unrelated_publisher_succeeded=true");
            } finally {
                blocker.rollback();
            }
            // The failed key is reusable because the timeout rolled its claim back.
            assertEquals(ErrandStatus.PUBLISHED,
                    publish.publish(legacy(publisher, "wallet-wait")).status());
            assertEquals(99900, balance(publisher));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void quotationRunsBeforeOpeningTheFinancialTransaction() {
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertFalse(TransactionSynchronizationManager.hasResource(pool));
            assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            assertEquals(0, metrics.get("peergrab.wallet.account.lock").timer().count());
            Object result = invocation.callRealMethod();
            assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            return result;
        }).when(pricing).quote(any());
        publish.publish(quoted("quote-transaction"));
        System.out.println("VERIFY quote_phase: transaction_active=false, connection_retained=false"
                + ", wallet_lock_not_yet_taken=true");
    }


    @Test
    void historicalRequestWithoutFullQuoteStillReplaysPersistedAmount() {
        var command = quoted("historical-snapshot");
        var first = publish.publish(command);
        jdbc.update("UPDATE publish_request SET quote_snapshot=NULL WHERE errand_id=?", first.errandId());
        jdbc.update("UPDATE pricing_rule SET active=0 WHERE id=5201");
        var replay = publish.publish(command);
        assertEquals(first.errandId(), replay.errandId());
        assertEquals(first.frozenCents(), replay.frozenCents());
        assertNull(replay.quote(), "An unavailable historical breakdown must not be invented");
        assertEquals(99700, balance(publisher));
    }

    @Test
    void existingTransactionIsRejectedBeforeAnyPublishWrite() {
        var outer = new org.springframework.transaction.support.TransactionTemplate(
                new DataSourceTransactionManager(pool));
        assertThrows(IllegalStateException.class, () -> outer.execute(status ->
                publish.publish(legacy(publisher, "nested-transaction"))));
        assertEquals(100000, balance(publisher));
        assertEquals(0, count("SELECT COUNT(*) FROM publish_request WHERE publisher_id=?", publisher));
    }

    @Test
    void competingPreparedPricesReplayTheCommittedWinnersSnapshot() throws Exception {
        CountDownLatch firstQuoted = new CountDownLatch(1);
        CountDownLatch secondQuoted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            String thread = Thread.currentThread().getName();
            if (thread.equals("quote-winner")) {
                firstQuoted.countDown();
                assertTrue(releaseFirst.await(10, TimeUnit.SECONDS));
            } else if (thread.equals("quote-competitor")) {
                secondQuoted.countDown();
                assertTrue(releaseSecond.await(10, TimeUnit.SECONDS));
            }
            return result;
        }).when(pricing).quote(any());
        ExecutorService winner = Executors.newSingleThreadExecutor(task -> new Thread(task, "quote-winner"));
        ExecutorService competitor = Executors.newSingleThreadExecutor(task -> new Thread(task, "quote-competitor"));
        var command = quoted("competing-prices");
        try {
            Future<PublishErrandService.Result> first = winner.submit(() -> publish.publish(command));
            assertTrue(firstQuoted.await(5, TimeUnit.SECONDS));
            jdbc.update("UPDATE pricing_rule SET base_fee_cents=900 WHERE id=5201");
            Future<PublishErrandService.Result> second = competitor.submit(() -> publish.publish(command));
            assertTrue(secondQuoted.await(5, TimeUnit.SECONDS));
            releaseFirst.countDown();
            var committed = first.get(5, TimeUnit.SECONDS);
            releaseSecond.countDown();
            var replay = second.get(5, TimeUnit.SECONDS);
            assertEquals(committed, replay);
            assertEquals(300, replay.quote().quote().feeCents());
            assertEquals(99700, balance(publisher));
            assertEquals(1, count("SELECT COUNT(*) FROM errand WHERE publisher_id=?", publisher));
            System.out.println("VERIFY competing_quotes: prepared_prices=300_and_1000"
                    + ", winner_and_replay_charge=300, debit_count=1");
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
            winner.shutdownNow();
            competitor.shutdownNow();
            assertTrue(winner.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(competitor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}
