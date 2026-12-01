package com.peergrab.it;

import com.peergrab.core.integration.auth.PasswordHasher;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.repository.identity.CredentialRepository;
import com.peergrab.core.service.identity.RegisterService;
import com.peergrab.core.service.trade.CacheEvictSupport;
import com.peergrab.core.service.trade.ConfirmErrandService;
import com.peergrab.core.service.trade.GrabErrandService;
import com.peergrab.core.service.trade.PublishErrandService;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

@SpringBootTest(properties = {
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.minimum-idle=0",
        "spring.datasource.hikari.connection-timeout=600",
        "peergrab.auth.registration-hash-concurrency=2"
})
@EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class TransactionBoundaryIT {
    @Autowired HikariDataSource pool;
    @Autowired JdbcTemplate jdbc;
    @Autowired PublishErrandService publish;
    @Autowired GrabErrandService grab;
    @Autowired ConfirmErrandService confirm;
    @Autowired RegisterService register;
    @MockitoSpyBean CacheEvictSupport cache;
    @MockitoSpyBean PasswordHasher password;
    @MockitoSpyBean CredentialRepository credentials;
    private final List<Long> errandIds = new ArrayList<>();
    private final List<String> usernames = new ArrayList<>();

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @AfterEach
    void cleanFixtures() {
        for (String username : usernames) {
            for (long userId : jdbc.queryForList("SELECT id FROM app_user WHERE username = ?", Long.class, username)) {
                jdbc.update("DELETE FROM user_credential WHERE user_id = ?", userId);
                jdbc.update("DELETE FROM user_role WHERE user_id = ?", userId);
                jdbc.update("DELETE FROM app_user WHERE id = ?", userId);
            }
        }
        for (long id : errandIds) {
            jdbc.update("DELETE FROM wallet_ledger WHERE ref_id = ?", id);
            jdbc.update("DELETE FROM escrow_order WHERE errand_id = ?", id);
            jdbc.update("DELETE FROM grab_record WHERE errand_id = ?", id);
            jdbc.update("DELETE FROM candidate_offer WHERE errand_id = ?", id);
            jdbc.update("DELETE FROM errand_status_log WHERE campus_id = 1 AND errand_id = ?", id);
            jdbc.update("DELETE FROM notification WHERE errand_id = ?", id);
            jdbc.update("DELETE FROM local_message WHERE msg_key IN (?, ?)", "confirm:" + id + ":0", "timeout:" + id + ":0");
            jdbc.update("DELETE FROM errand WHERE id = ?", id);
            jdbc.update("DELETE FROM wallet_account WHERE owner_id = ? AND owner_type IN ('ESCROW', 'COMMISSION')", id);
        }
        if (!errandIds.isEmpty()) {
            jdbc.update("UPDATE wallet_account SET available = available + ?, version = version + 1 "
                    + "WHERE owner_id = 1001 AND owner_type = 'USER'", 600L * errandIds.size());
        }
    }

    @Test
    void slowCacheAfterConfirmationDoesNotRetainConnections() throws Exception {
        long first = lockedErrand(2001);
        long second = lockedErrand(2002);
        var inCache = new CountDownLatch(2);
        var releaseCache = new CountDownLatch(1);
        for (long id : List.of(first, second)) {
            doAnswer(call -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                inCache.countDown();
                assertTrue(releaseCache.await(5, TimeUnit.SECONDS));
                throw new IllegalStateException("slow cache failed");
            }).when(cache).evictAfterCommit(id);
        }

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var firstCall = executor.submit(() -> confirm.confirm(new ConfirmErrandService.Command(first, 2001)));
            var secondCall = executor.submit(() -> confirm.confirm(new ConfirmErrandService.Command(second, 2002)));
            try {
                assertTrue(inCache.await(5, TimeUnit.SECONDS));
                assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
                assertEquals(2, jdbc.queryForObject(
                        "SELECT COUNT(*) FROM errand WHERE id IN (?, ?) AND status = 'ACCEPTED'", Integer.class, first, second));
            } finally {
                releaseCache.countDown();
            }
            firstCall.get(5, TimeUnit.SECONDS);
            secondCall.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void confirmationChecksDeadlineAfterWaitingForTaskRow() throws Exception {
        long id = lockedErrand(2001);
        jdbc.update("UPDATE errand SET confirm_deadline_at = TIMESTAMPADD(MICROSECOND, 800000, NOW(3)) WHERE id = ?", id);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor(); var blocker = pool.getConnection()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement locked = blocker.prepareStatement("SELECT id FROM errand WHERE id = ? FOR UPDATE")) {
                locked.setLong(1, id);
                try (var row = locked.executeQuery()) {
                    assertTrue(row.next());
                }
            }

            var attempted = new CountDownLatch(1);
            var call = executor.submit(() -> {
                attempted.countDown();
                return assertThrows(BizException.class, () -> confirm.confirm(new ConfirmErrandService.Command(id, 2001))).code();
            });
            try {
                assertTrue(attempted.await(3, TimeUnit.SECONDS));
                long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
                while (pool.getHikariPoolMXBean().getActiveConnections() != 2 && System.nanoTime() < end) {
                    Thread.sleep(5);
                }
                assertEquals(2, pool.getHikariPoolMXBean().getActiveConnections());
                try (var stmt = blocker.createStatement(); var waitForDatabaseClock = stmt.executeQuery("SELECT SLEEP(0.9)")) {
                    assertTrue(waitForDatabaseClock.next());
                }
            } finally {
                blocker.rollback();
            }
            assertEquals(ErrorCode.CONFIRM_DEADLINE_EXPIRED, call.get(5, TimeUnit.SECONDS));
        }
        assertEquals(ErrandStatus.LOCKED.name(),
                jdbc.queryForObject("SELECT status FROM errand WHERE id = ?", String.class, id));
    }

    @Test
    void registrationHashFreesPoolAndFailedCredentialsRollBackIdentity() throws Exception {
        var hashing = new CountDownLatch(2);
        var releaseHash = new CountDownLatch(1);
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            hashing.countDown();
            assertTrue(releaseHash.await(5, TimeUnit.SECONDS));
            return call.callRealMethod();
        }).when(password).hash("test-password-123");

        var first = registration();
        var second = registration();
        var rejected = registration();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> register.register(first));
            var b = executor.submit(() -> register.register(second));
            try {
                assertTrue(hashing.await(5, TimeUnit.SECONDS));
                assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
                assertEquals(1, jdbc.queryForObject("SELECT 1", Integer.class));
                assertEquals(ErrorCode.TOO_MANY_ATTEMPTS,
                        assertThrows(BizException.class, () -> register.register(rejected)).code());
            } finally {
                releaseHash.countDown();
            }
            assertTrue(a.get(5, TimeUnit.SECONDS).active());
            assertTrue(b.get(5, TimeUnit.SECONDS).active());
        }

        doThrow(new IllegalStateException("credentials unavailable")).when(credentials).upsert(anyLong(), anyString());
        var rolledBack = registration();
        assertThrows(IllegalStateException.class, () -> register.register(rolledBack));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE username = ?", Integer.class, rolledBack.username()));
    }

    private RegisterService.Command registration() {
        String username = "tx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        usernames.add(username);
        return new RegisterService.Command(username, "test-password-123", "测试同学", 1L);
    }

    private long lockedErrand(long runner) {
        long id = publish.publish(new PublishErrandService.Command(
                1L, 1001L, ErrandType.DELIVERY, "事务边界测试", 600L, 1)).errandId();
        errandIds.add(id);
        var result = grab.grab(new GrabErrandService.Command(id, runner, UUID.randomUUID().toString()));
        assertTrue(result.grabbed(), () -> "抢单失败 " + result.code());
        return id;
    }
}
