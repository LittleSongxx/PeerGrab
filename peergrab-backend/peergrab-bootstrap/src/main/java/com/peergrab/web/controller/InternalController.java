package com.peergrab.web.controller;

import com.peergrab.core.service.query.BloomRebuildService;
import com.peergrab.core.service.query.CacheConsistencyCheckService;
import com.peergrab.core.service.query.ErrandCachePrewarmService;
import com.peergrab.core.service.query.ErrandDetailService;
import com.peergrab.core.service.admin.AdminAuditService;
import com.peergrab.core.service.ops.OutboxAdminService;
import com.peergrab.shared.Result;
import com.peergrab.web.auth.CurrentUser;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.core.model.identity.Role;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.List;

/**
 * 内部观测端点：压测取数与运维动作用。
 *
 * Internal operations require the configured arbitrator identity as well as authentication.
 */
@RestController
@RequestMapping("/api/internal")
public class InternalController {

    private final ErrandDetailService detailService;
    private final CacheConsistencyCheckService checkService;
    private final BloomRebuildService bloomRebuildService;
    private final ErrandCachePrewarmService prewarmService;
    private final OutboxAdminService fundOutbox;
    private final AdminAuditService adminAudit;

    public InternalController(ErrandDetailService detailService,
                              CacheConsistencyCheckService checkService,
                              BloomRebuildService bloomRebuildService,
                              ErrandCachePrewarmService prewarmService,
                              OutboxAdminService fundOutbox,
                              AdminAuditService adminAudit) {
        this.detailService = detailService;
        this.checkService = checkService;
        this.bloomRebuildService = bloomRebuildService;
        this.prewarmService = prewarmService;
        this.fundOutbox = fundOutbox;
        this.adminAudit = adminAudit;
    }

    private void requireArbitrator() {
        if (!CurrentUser.hasRole(Role.ARBITRATOR)) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "仅仲裁员可以执行内部操作");
        }
    }

    /** 缓存统计：S3 压测的命中率取这里 */
    @GetMapping("/cache-stats")
    public Result<Map<String, Object>> cacheStats() {
        requireArbitrator();
        return Result.ok(Map.of(
                "requests", detailService.requestCount(),
                "cacheHits", detailService.cacheHitCount(),
                "dbLoads", detailService.dbLoadCount(),
                "staleReturns", detailService.staleReturnCount(),
                "degradedReads", detailService.degradedReadCount(),
                "degradedLocalHits", detailService.degradedLocalHitCount(),
                "hitRate", detailService.hitRate()));
    }

    @PostMapping("/cache-stats/reset")
    public Result<Void> resetStats() {
        requireArbitrator();
        detailService.resetStats();
        return Result.ok(null);
    }

    /** 手动触发一轮一致性校验，返回差异数 */
    @PostMapping("/cache-check")
    public Result<Map<String, Object>> cacheCheck() {
        requireArbitrator();
        return Result.ok(Map.of("diffs", checkService.runOnce()));
    }

    /**
     * 维护窗口／压测前批量预热详情缓存。仅仲裁员可调用，且请求由 application
     * 层限制为最多 1000 个正数 ID；不暴露任意 SQL 或缓存 key。
     */
    @PostMapping("/cache-prewarm")
    public Result<ErrandCachePrewarmService.Result> cachePrewarm(
            @RequestBody CachePrewarmRequest request) {
        requireArbitrator();
        return Result.ok(prewarmService.prewarm(request == null ? List.of() : request.errandIds()));
    }

    public record CachePrewarmRequest(List<Long> errandIds) {}

    /** 手动重建布隆（批量造数后调用） */
    @PostMapping("/bloom-rebuild")
    public Result<Map<String, Object>> bloomRebuild() {
        requireArbitrator();
        return Result.ok(Map.of("registered", bloomRebuildService.rebuild()));
    }

    /** 资金事件死信列表：只暴露业务键、类型、重试次数和最后错误，不暴露任意 SQL。 */
    @GetMapping("/outbox/dead")
    public Result<Map<String, Object>> deadOutbox(
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        requireArbitrator();
        int bounded = Math.min(Math.max(limit, 1), 100);
        return Result.ok(Map.of(
                "count", fundOutbox.countDead(),
                "items", fundOutbox.dead(bounded)));
    }

    /** 人工重放死信：DEAD -> PENDING；重复调用对非 DEAD 记录无副作用。 */
    @PostMapping("/outbox/replay")
    public Result<Map<String, Object>> replayOutbox(@RequestBody ReplayRequest request) {
        requireArbitrator();
        if (request == null || request.bizNo() == null || request.bizNo().isBlank()) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "bizNo 必填");
        }
        boolean replayed = fundOutbox.replay(request.bizNo());
        adminAudit.record(CurrentUser.get(), "OUTBOX_REPLAY", "FUND_EVENT", 0L,
                Map.of("bizNo", request.bizNo(), "replayed", replayed));
        return Result.ok(Map.of("bizNo", request.bizNo(), "replayed", replayed));
    }

    public record ReplayRequest(String bizNo) {}
}
