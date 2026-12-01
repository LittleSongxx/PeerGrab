package com.peergrab.core.service.trade;

import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.repository.grab.RunnerQuotaRepository;
import com.peergrab.core.model.grab.GrabRecord;
import com.peergrab.core.repository.grab.GrabRecordRepository;
import com.peergrab.core.repository.wallet.WalletRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 抢单的事务性步骤，单独成 Bean 是为了避开 @Transactional 的经典失效场景：
 * 同类内部方法自调用会绕过 Spring 代理，事务注解根本不生效。
 *
 * GrabErrandService 里的 Redis 补偿必须在事务之外，
 * 事务内同时登记首轮超时 Outbox；MQ 投递仍在提交后执行。
 */
@Service
public class GrabTransactionalStep {

    private final ErrandRepository errandRepository;
    private final GrabRecordRepository grabRecordRepository;
    private final RunnerQuotaRepository runnerQuotaRepository;
    private final WalletRepository walletRepository;
    private final TimeoutTransferStep timeoutStep;
    private final int maxOngoing;

    public GrabTransactionalStep(ErrandRepository errandRepository,
                                 GrabRecordRepository grabRecordRepository,
                                 RunnerQuotaRepository runnerQuotaRepository,
                                 WalletRepository walletRepository,
                                 TimeoutTransferStep timeoutStep,
                                 @org.springframework.beans.factory.annotation.Value("${peergrab.credit.max-ongoing:5}") int maxOngoing) {
        this.errandRepository = errandRepository;
        this.grabRecordRepository = grabRecordRepository;
        this.runnerQuotaRepository = runnerQuotaRepository;
        this.walletRepository = walletRepository;
        this.timeoutStep = timeoutStep;
        this.maxOngoing = maxOngoing;
    }

    public enum LockResult { GRABBED, CONFLICT, QUOTA_FULL }

    /**
     * 额度检查与任务 CAS 在同一事务内；抢中即占用额度。
     */
    @Transactional(rollbackFor = Exception.class)
    public LockResult lockAndRecord(long campusId, long errandId, long runnerId, long expectedVersion,
                                 int seq, int round, long recordId, ErrandStatus fromStatus, String requestId) {
        if (!runnerQuotaRepository.lockAndHasCapacity(runnerId, maxOngoing)) {
            return LockResult.QUOTA_FULL;
        }
        int affected = errandRepository.casLockForRunner(errandId, runnerId, expectedVersion);
        if (affected == 0) {
            // 状态已被别人改掉，说明这个名额被别人抢走了
            return LockResult.CONFLICT;
        }
        // 抢中即占用额度，同时保证收款账户存在：结算时不会再因缺账户而让任务中毒。
        walletRepository.ensureUserAccount(runnerId);
        try {
            grabRecordRepository.insert(GrabRecord.grabbed(recordId, campusId, errandId, runnerId,
                    seq, round, requestId));
        } catch (DuplicateKeyException e) {
            // 唯一索引兜底触发：抛出去让事务回滚，CAS 的更新也会一起撤销
            throw new DuplicateKeyException(
                    "抢单记录唯一索引冲突 errandId=" + errandId + " runnerId=" + runnerId + " seq=" + seq, e);
        }
        errandRepository.appendStatusLog(errandId, fromStatus, ErrandStatus.LOCKED, round, runnerId);
        // Join this transaction: a committed grab always has a durable timeout record.
        // If registration fails, roll back the task CAS and grab record together.
        timeoutStep.enqueueTimeout(errandId, round, expectedVersion + 1);
        return LockResult.GRABBED;
    }
}
