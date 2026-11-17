package com.peergrab.core.repository.errand;

import com.peergrab.core.model.errand.ErrandStatusChange;

import java.util.Optional;


import com.peergrab.core.model.errand.Errand;

import java.time.Instant;
import java.util.List;

/**
 * 任务列表、分页和时间线查询接口；状态条件更新由 ErrandRepository 完成。
 * 同时支持页码与游标分页，深页优先使用游标，避免大 OFFSET 扫描。
 */
public interface ErrandQueryRepository {

    /** 任务广场：按校区 + 状态查，默认只查 PUBLISHED。走 idx_campus_status */
    List<Errand> list(long campusId, String status, int page, int size);

    /**
     * 任务广场游标分页：按 created_at DESC, id DESC 稳定排序。
     *
     * beforeCreatedAt/beforeId 为空表示第一页；非空时只取游标之后的数据。
     */
    List<CursorItem> listByCursor(long campusId, String status, Instant beforeCreatedAt, Long beforeId, int size);

    /** 我发布的。走 idx_publisher */
    List<Errand> listByPublisher(long publisherId, int page, int size);

    /** 我抢中的（历史所有轮次都算）。走 grab_record.idx_runner 反查 */
    List<Errand> listByRunner(long runnerId, int page, int size);

    /** 状态审计时间线 */
    List<ErrandStatusChange> statusLog(long campusId, long errandId);

    /**
     * 随机抽样任务 id，供一致性校验 job 使用。
     * ORDER BY RAND() 适用于万级数据；十万级以上改按 id 分段随机。
     */
    List<Long> sampleIds(int limit);

    /** 全量投影重建用主键游标扫描，避免 ORDER BY RAND() 与一次装载全表。 */
    List<Long> scanIdsAfter(long afterId, int limit);

    /** 跑腿占用额度数（已抢中或接单、尚未送达）：前置资格检查用，事务内以 RunnerQuotaRepository 为准。 */
    int countOngoingByRunner(long runnerId);

    /** 跑腿已完成（SETTLED）的任务数，用于公开主页展示。默认 0 兼容测试替身。 */
    default long countCompletedByRunner(long runnerId) {
        return 0L;
    }



    record CursorItem(Errand errand, Instant createdAt) {}
}
