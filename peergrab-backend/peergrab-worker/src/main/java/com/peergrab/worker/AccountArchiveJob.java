package com.peergrab.worker;

import com.peergrab.core.repository.wallet.AccountArchiveRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;

/**
 * 钱包账户归档 job（V8）：终态任务超过保留期后，把零余额的 ESCROW/COMMISSION 账户
 * 搬进 {@code wallet_account_archive} 并从 {@code wallet_account} 删除，控制账户表行数。
 *
 * <p>归档只动"快照行"，流水与托管单这类审计/账务事实不归档，因此不会制造对账差异：
 * 候选账户余额必须为 0、托管单不能是 HELD；插入归档与删除源行在同一个事务里，
 * 源行先被 {@code SELECT ... FOR UPDATE SKIP LOCKED} 锁住，并发入账不会归档到非零账户。</p>
 */
@Component
@WorkerRole("maintenance")
public class AccountArchiveJob {

    private static final Logger log = LoggerFactory.getLogger(AccountArchiveJob.class);
    private static final String REASON_PREFIX = "terminal-errand-archive:";

    private final AccountArchiveRepository archiveRepository;
    private final TransactionOperations transaction;
    private final boolean enabled;
    private final int archiveDays;
    private final int batchSize;
    private final int maxBatches;

    @Autowired
    public AccountArchiveJob(AccountArchiveRepository archiveRepository,
                             TransactionOperations transaction,
                             @Value("${peergrab.retention.enabled:true}") boolean enabled,
                             @Value("${peergrab.retention.account-archive-days:90}") int archiveDays,
                             @Value("${peergrab.retention.account-archive-batch-size:200}") int batchSize,
                             @Value("${peergrab.retention.max-batches:20}") int maxBatches) {
        this.archiveRepository = archiveRepository;
        this.transaction = transaction;
        this.enabled = enabled;
        this.archiveDays = Math.max(1, archiveDays);
        this.batchSize = Math.max(1, batchSize);
        this.maxBatches = Math.max(1, maxBatches);
    }

    @Scheduled(cron = "${peergrab.retention.account-archive-cron:0 0 5 * * ?}",
            scheduler = "maintenanceTaskScheduler")
    @net.javacrumbs.shedlock.spring.annotation.SchedulerLock(name="account-archive", lockAtMostFor="PT10M", lockAtLeastFor="PT1M")
    public void run() {
        archive();
    }

    /** 可被测试直接调用；返回本轮归档账户数。 */
    public int archive() {
        if (!enabled) {
            return 0;
        }
        int total = 0;
        for (int batch = 0; batch < maxBatches; batch++) {
            try {
                Integer moved = transaction.execute(status -> {
                    List<AccountArchiveRepository.ArchivedAccount> candidates =
                            archiveRepository.lockArchiveCandidates(archiveDays, batchSize);
                    if (candidates.isEmpty()) {
                        return 0;
                    }
                    return archiveRepository.archive(candidates, REASON_PREFIX + archiveDays + "d");
                });
                int archived = moved == null ? 0 : moved;
                total += archived;
                log.info("账户归档批次完成 archived={} days={} batchIndex={}", archived, archiveDays, batch);
                if (archived < batchSize) {
                    break;
                }
            } catch (RuntimeException e) {
                log.warn("账户归档批次失败，下一轮重试 days={} batchSize={}", archiveDays, batchSize, e);
                break;
            }
        }
        if (total > 0) {
            log.info("账户归档完成 archived={} days={}", total, archiveDays);
        }
        return total;
    }
}
