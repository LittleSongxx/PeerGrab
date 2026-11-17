package com.peergrab.core.repository.wallet;

import com.peergrab.core.repository.recon.JdbcReconRepository;

import com.peergrab.core.model.wallet.AccountType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 账户归档候选条件与"归档+删除"原子性（H2 MySQL 模式）。 */
class JdbcAccountArchiveRepositoryTest {

    private JdbcTemplate jdbc;
    private JdbcAccountArchiveRepository repository;
    private TransactionTemplate template;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:archive_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE errand (id BIGINT PRIMARY KEY, campus_id BIGINT, status VARCHAR(16), "
                + "publisher_id BIGINT DEFAULT 1001, grabber_id BIGINT DEFAULT 2001, updated_at TIMESTAMP(3))");
        jdbc.execute("CREATE TABLE escrow_order (id BIGINT PRIMARY KEY, errand_id BIGINT, status VARCHAR(16), "
                + "publisher_id BIGINT DEFAULT 1001, amount BIGINT DEFAULT 500)");
        jdbc.execute("""
                CREATE TABLE arbitration_record (id BIGINT PRIMARY KEY, errand_id BIGINT, favor VARCHAR(16),
                    biz_no VARCHAR(64), runner_gross_cents BIGINT, runner_net_cents BIGINT,
                    commission_cents BIGINT, publisher_refund_cents BIGINT)
                """);
        jdbc.execute("""
                CREATE TABLE wallet_ledger (
                    id BIGINT PRIMARY KEY, biz_no VARCHAR(64), account_id BIGINT, user_id BIGINT,
                    direction VARCHAR(8), amount BIGINT, balance_after BIGINT, account_version BIGINT,
                    ref_type VARCHAR(24), ref_id BIGINT)
                """);
        jdbc.execute("""
                CREATE TABLE wallet_hold (
                    id BIGINT PRIMARY KEY, biz_no VARCHAR(64), user_id BIGINT, amount_cents BIGINT,
                    status VARCHAR(16), ref_type VARCHAR(24), ref_id BIGINT,
                    created_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP, released_at TIMESTAMP(3))
                """);
        jdbc.execute("""
                CREATE TABLE wallet_account (
                    id BIGINT PRIMARY KEY, owner_id BIGINT NOT NULL, owner_type VARCHAR(16) NOT NULL,
                    available BIGINT NOT NULL, frozen BIGINT NOT NULL, version BIGINT NOT NULL,
                    created_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP)
                """);
        jdbc.execute("""
                CREATE TABLE wallet_account_archive (
                    id BIGINT PRIMARY KEY, owner_id BIGINT NOT NULL, owner_type VARCHAR(16) NOT NULL,
                    available BIGINT NOT NULL, frozen BIGINT NOT NULL, version BIGINT NOT NULL,
                    created_at TIMESTAMP(3) NOT NULL, archived_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP,
                    archive_reason VARCHAR(64) NOT NULL, CONSTRAINT uk_archive_owner UNIQUE (owner_id, owner_type))
                """);
        repository = new JdbcAccountArchiveRepository(jdbc);
        template = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    private void errand(long id, String status, int daysAgo) {
        jdbc.update("INSERT INTO errand (id, campus_id, status, updated_at) VALUES (?, 7, ?, TIMESTAMPADD(DAY, ?, NOW(3)))",
                id, status, -daysAgo);
    }

    private void account(long id, long ownerId, String type, long available, long frozen) {
        jdbc.update("""
                INSERT INTO wallet_account (id, owner_id, owner_type, available, frozen, version)
                VALUES (?, ?, ?, ?, ?, 1)
                """, id, ownerId, type, available, frozen);
    }

    @Test
    @DisplayName("仅归档：终态超期 + 零余额 + 托管单非 HELD 的 ESCROW/COMMISSION 账户")
    void onlyEligibleAccountsAreArchived() {
        errand(1, "SETTLED", 100);
        account(11, 1, "ESCROW", 0, 0);
        account(12, 1, "COMMISSION", 0, 0);
        jdbc.update("INSERT INTO escrow_order (id, errand_id, status) VALUES (21, 1, 'RELEASED')");

        errand(2, "SETTLED", 100);        // 余额非零
        account(13, 2, "COMMISSION", 5, 0);
        errand(3, "SETTLED", 100);        // 托管单仍 HELD
        account(14, 3, "ESCROW", 0, 0);
        jdbc.update("INSERT INTO escrow_order (id, errand_id, status) VALUES (22, 3, 'HELD')");
        errand(4, "PUBLISHED", 100);      // 非终态
        account(15, 4, "ESCROW", 0, 0);
        errand(5, "SETTLED", 10);         // 未超保留期
        account(16, 5, "ESCROW", 0, 0);
        errand(7, "SETTLED", 100);        // 快照零余额但流水净额非零：归档会隐藏资金，必须排除
        account(20, 7, "ESCROW", 0, 0);
        jdbc.update("INSERT INTO wallet_ledger (id,biz_no,account_id,user_id,direction,amount,balance_after,account_version,ref_type,ref_id) VALUES (71,'escrow:7',20,1001,'CREDIT',100,100,1,'ESCROW',7)");

        int archived = template.execute(status -> {
            var candidates = repository.lockArchiveCandidates(90, 10);
            assertEquals(2, candidates.size());
            assertEquals(java.util.Set.of(11L, 12L),
                    java.util.Set.of(candidates.get(0).id(), candidates.get(1).id()));
            assertEquals(AccountType.ESCROW, candidates.get(0).ownerType());
            return repository.archive(candidates, "terminal-errand-archive:90d");
        });

        assertEquals(2, archived);
        assertEquals(2, count("SELECT COUNT(*) FROM wallet_account_archive"));
        assertEquals(0, count("SELECT COUNT(*) FROM wallet_account WHERE id IN (11,12)"));
        assertEquals(1, count("SELECT COUNT(*) FROM wallet_account WHERE id = 13"));
        assertEquals(1, count("SELECT COUNT(*) FROM wallet_account WHERE id = 14"));
        assertEquals(1, count("SELECT COUNT(*) FROM wallet_account WHERE id = 15"));
        assertEquals(1, count("SELECT COUNT(*) FROM wallet_account WHERE id = 16"));
        assertEquals(1, count("SELECT COUNT(*) FROM wallet_account WHERE id = 20"),
                "流水净额非零的系统户不能归档");

        Integer second = template.execute(status -> repository.lockArchiveCandidates(90, 10).size());
        assertEquals(0, second, "源行删除后不会重复归档");
    }

    @Test
    @DisplayName("归档零余额系统户不会制造对账差异（L1/L2/L3/L4 全部为空）")
    void archiveDoesNotCreateReconDiffs() {
        // 一笔完整闭环：平台出账 -> 托管入账 -> 结算出托管 -> 跑腿/佣金入账；托管户归零。
        errand(6, "SETTLED", 100);
        account(17, 6, "ESCROW", 0, 0);
        account(18, 6, "COMMISSION", 25, 0);
        account(19, 2001, "USER", 475, 0);
        jdbc.update("""
                INSERT INTO wallet_account (id, owner_id, owner_type, available, frozen, version)
                VALUES (1000, 0, 'PLATFORM', 1_000_000, 0, 0)
                """);
        jdbc.update("INSERT INTO escrow_order (id, errand_id, status) VALUES (26, 6, 'RELEASED')");
        jdbc.update("INSERT INTO wallet_ledger (id,biz_no,account_id,user_id,direction,amount,balance_after,account_version,ref_type,ref_id) VALUES (61,'escrow:6',1000,1001,'DEBIT',500,999500,1,'ESCROW',6)");
        jdbc.update("INSERT INTO wallet_ledger (id,biz_no,account_id,user_id,direction,amount,balance_after,account_version,ref_type,ref_id) VALUES (62,'escrow:6',17,1001,'CREDIT',500,500,1,'ESCROW',6)");
        jdbc.update("INSERT INTO wallet_ledger (id,biz_no,account_id,user_id,direction,amount,balance_after,account_version,ref_type,ref_id) VALUES (63,'settle:6',17,1001,'DEBIT',500,0,2,'SETTLE',6)");
        jdbc.update("INSERT INTO wallet_ledger (id,biz_no,account_id,user_id,direction,amount,balance_after,account_version,ref_type,ref_id) VALUES (64,'settle:6',19,2001,'CREDIT',475,475,1,'SETTLE',6)");
        jdbc.update("INSERT INTO wallet_ledger (id,biz_no,account_id,user_id,direction,amount,balance_after,account_version,ref_type,ref_id) VALUES (65,'settle:6',18,1001,'CREDIT',25,25,1,'SETTLE',6)");

        int archived = template.execute(status -> {
            var candidates = repository.lockArchiveCandidates(90, 10);
            return repository.archive(candidates, "terminal-errand-archive:90d");
        });
        assertEquals(1, archived, "只有零余额的 ESCROW 被归档；佣金户有 25 分余额需保留");
        assertEquals(1, count("SELECT COUNT(*) FROM wallet_account_archive"));
        assertEquals(0, count("SELECT COUNT(*) FROM wallet_account WHERE id = 17"));

        var recon = new JdbcReconRepository(jdbc);
        assertEquals(0, recon.debitMinusCredit(), "L1 借贷平衡不受归档影响（流水未删）");
        assertTrue(recon.findSnapshotDiffs().isEmpty(), "L2 系统户快照：归档行已删除，不产生差异");
        assertTrue(recon.findUserBalanceDiffs().isEmpty(), "L2 用户户快照口径不变");
        assertTrue(recon.findEscrowClosureDiffs().isEmpty(), "L3 归档后仍能定位账户并核对结算流水");
        assertTrue(recon.findHoldDiffs().isEmpty(), "L4 冻结口径：无 HELD 冻结记录");
    }

    @Test
    @DisplayName("参数校验：天数或批次非法时提前失败")
    void rejectsInvalidParameters() {
        assertThrows(IllegalArgumentException.class, () -> repository.lockArchiveCandidates(0, 10));
        assertThrows(IllegalArgumentException.class, () -> repository.lockArchiveCandidates(90, 0));
        assertEquals(0, repository.archive(java.util.List.of(), "noop"));
    }

    private int count(String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }
}
