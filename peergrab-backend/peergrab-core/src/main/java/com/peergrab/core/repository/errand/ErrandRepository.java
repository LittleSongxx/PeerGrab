package com.peergrab.core.repository.errand;

import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 任务数据访问接口，由同包 JDBC 实现负责查询、CAS 与持久化。
 * 调用方通过接口表达数据访问需求，不直接组织 SQL。
 */
public interface ErrandRepository {

    void insert(Errand errand);

    Optional<Errand> findById(long errandId);

    /** Lock the target row before checking the database confirmation clock. */
    default Optional<Errand> findForConfirmation(long errandId) {
        return findById(errandId);
    }

    /**
     * 批量读取任务详情，供只读缓存预热使用。
     *
     * 默认实现保留旧适配器和测试替身的兼容性；JDBC 适配器会覆盖为一条
     * 主键 IN 查询，避免预热时重新引入 N+1 回源。
     */
    default List<Errand> findByIds(List<Long> errandIds) {
        if (errandIds == null || errandIds.isEmpty()) return List.of();
        return errandIds.stream()
                .filter(id -> id != null && id > 0)
                .distinct()
                .map(this::findById)
                .flatMap(Optional::stream)
                .toList();
    }

    /**
     * 抢单的核心 CAS：只有当前状态与版本号都匹配时才更新成功。
     *
     * @return 影响行数。0 表示状态已被别人改掉（抢单失败），1 表示抢中。
     *         用 affectedRows 判定而不是先查后改，是为了让判断和更新成为数据库层的一个原子动作。
     */
    int casLockForRunner(long errandId, long runnerId, long expectedVersion);

    /** 发布：DRAFT -> PUBLISHED，同样用 CAS 保证不会重复发布 */
    int casPublish(long errandId, long expectedVersion);

    void appendStatusLog(long errandId, ErrandStatus from, ErrandStatus to, int round, long operatorId);

    /** 跑腿确认接单：LOCKED -> ACCEPTED，只有当前抢中者本人能确认 */
    int casAccept(long errandId, long runnerId, long expectedVersion);

    /**
     * 超时流转给下一位：LOCKED -> LOCKED，round+1。
     * 条件里带 round 是幂等的关键——旧轮次的消息 CAS 必然失败。
     */
    int casTransferToNext(long errandId, long nextRunnerId, long expectedVersion, int expectedRound);

    /** 候选队列空，回退重新开放：LOCKED -> PUBLISHED，名额还回去 */
    int casRevertToPublished(long errandId, long expectedVersion, int expectedRound);

    /** 以数据库时间和持久截止时间判断本轮是否到期，取候选前先检查。 */
    boolean confirmTimeoutDue(long errandId, int expectedRound);

    /** 兜底扫描：按持久截止时间与宽限秒数查找 LOCKED 任务。 */
    List<Errand> findConfirmTimeout(long graceSeconds, int limit);

    /** 带时间和 id 游标，避免最早的一批持续失败时饿死后续任务。 */
    List<Errand> findConfirmTimeoutAfter(long graceSeconds, Instant afterAt, long afterId, int limit);

    /** 跑腿取货：ACCEPTED -> PICKED_UP */
    int casPickUp(long errandId, long runnerId, long expectedVersion);

    /** 跑腿送达：PICKED_UP -> DELIVERED，同时写 delivered_at（自动结算扫描要用） */
    int casDeliver(long errandId, long runnerId, long expectedVersion);

    /**
     * 结算：DELIVERED -> SETTLED。
     * 这是并发重复结算的第一道闸门；随后校验 escrow 状态 CAS 与 ledger 唯一索引。
     */
    int casSettle(long errandId, long expectedVersion);

    /** 自动结算的独立 CAS：只有数据库认定截止时间已过才可完成。 */
    int casAutoSettle(long errandId, long expectedVersion);

    /** 仲裁退款：DISPUTED -> REFUNDED */
    int casRefundFromDispute(long errandId, long expectedVersion);

    /** 发单人取消：DRAFT/PUBLISHED -> CANCELLED，名额清零 */
    int casCancel(long errandId, long expectedVersion);

    /** 发起争议：ACCEPTED/PICKED_UP/DELIVERED -> DISPUTED */
    int casDispute(long errandId, long expectedVersion);

    /** 仲裁支持跑腿：DISPUTED -> SETTLED */
    int casSettleFromDispute(long errandId, long expectedVersion);

    /** 兜底扫描：按持久截止时间查找可自动结算任务。 */
    List<Errand> findAutoSettleDue(long graceSeconds, int limit);

    /** 带时间和 id 游标，避免最早的一批持续失败时饿死后续任务。 */
    List<Errand> findAutoSettleDueAfter(long graceSeconds, Instant afterAt, long afterId, int limit);
}
