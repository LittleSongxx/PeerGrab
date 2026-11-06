package com.peergrab.infrastructure.persistence;

import com.peergrab.domain.wallet.model.AccountType;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 提现冻结/解冻/放款 CAS 的数据库语义（H2 MySQL 模式）。 */
class JdbcWalletRepositoryHoldTest {

    private JdbcTemplate jdbc;
    private JdbcWalletRepository repository;
    private long accountId;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:wallet_hold_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE wallet_account (
                    id BIGINT PRIMARY KEY, owner_id BIGINT NOT NULL, owner_type VARCHAR(16) NOT NULL,
                    available BIGINT NOT NULL DEFAULT 0, frozen BIGINT NOT NULL DEFAULT 0,
                    version BIGINT NOT NULL DEFAULT 0, created_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP,
                    CONSTRAINT uk_owner UNIQUE (owner_id, owner_type))
                """);
        jdbc.update("""
                INSERT INTO wallet_account (id, owner_id, owner_type, available, frozen, version)
                VALUES (20, 2001, 'USER', 1000, 0, 2)
                """);
        accountId = 20L;
        repository = new JdbcWalletRepository(jdbc, new SimpleMeterRegistry(), new SnowflakeIdGenerator(0));
    }

    @Test
    @DisplayName("冻结：available -> frozen，总额与 version 不变")
    void freezeMovesAvailableWithoutChangingTotalOrVersion() {
        assertEquals(1, repository.casFreeze(accountId, Money.ofCents(300)));
        var account = repository.findById(accountId).orElseThrow();
        assertEquals(700, account.available().cents());
        assertEquals(300, account.frozen().cents());
        assertEquals(1000, account.total().cents());
        assertEquals(2, account.version(), "冻结不推进 version，保持最近流水的版本口径");
    }

    @Test
    @DisplayName("冻结不能超过可用余额；解冻不能超过冻结余额（余额永不为负）")
    void freezeAndUnfreezeRespectBalanceFloors() {
        assertEquals(0, repository.casFreeze(accountId, Money.ofCents(1001)));
        assertEquals(0, repository.casUnfreeze(accountId, Money.ofCents(1)));

        assertEquals(1, repository.casFreeze(accountId, Money.ofCents(400)));
        assertEquals(0, repository.casFreeze(accountId, Money.ofCents(700)));
        assertEquals(1, repository.casUnfreeze(accountId, Money.ofCents(150)));
        var account = repository.findById(accountId).orElseThrow();
        assertEquals(750, account.available().cents());
        assertEquals(250, account.frozen().cents());
        assertEquals(2, account.version());
    }

    @Test
    @DisplayName("放款：frozen 减少、version+1；超过冻结余额返回 0")
    void settleHoldConsumesFrozenAndAdvancesVersion() {
        assertEquals(1, repository.casFreeze(accountId, Money.ofCents(300)));
        assertEquals(0, repository.casSettleHold(accountId, Money.ofCents(301)));
        assertEquals(1, repository.casSettleHold(accountId, Money.ofCents(100)));
        var account = repository.findById(accountId).orElseThrow();
        assertEquals(700, account.available().cents());
        assertEquals(200, account.frozen().cents());
        assertEquals(3, account.version());
        assertEquals(900, account.total().cents());
    }

    @Test
    @DisplayName("账户类型包含 PLATFORM 且按 owner/type 唯一")
    void platformAccountTypeIsPersisted() {
        jdbc.update("""
                INSERT INTO wallet_account (id, owner_id, owner_type, available, frozen, version)
                VALUES (1000, 0, 'PLATFORM', 100000000, 0, 0)
                """);
        var platform = repository.findByOwner(0L, AccountType.PLATFORM).orElseThrow();
        assertEquals(1000, platform.id());
        assertEquals(100_000_000, platform.available().cents());
    }
}
