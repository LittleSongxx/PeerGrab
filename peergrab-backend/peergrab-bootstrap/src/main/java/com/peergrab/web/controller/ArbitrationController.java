package com.peergrab.web.controller;

import com.peergrab.core.service.trade.ArbitrateErrandService;
import com.peergrab.core.service.admin.AdminAuditService;
import com.peergrab.core.service.dispute.DisputeQueryService;
import com.peergrab.core.service.security.ActorRolePolicy;
import com.peergrab.core.model.errand.ArbitrationFavor;
import com.peergrab.web.auth.CurrentUser;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 仲裁工作台接口（ARBITRATOR；ADMIN 只读见 AdminDisputeController）。
 *
 * <ul>
 *   <li>GET  /api/arbitration/disputes?status=OPEN|ARBITRATING|RESOLVED|ALL —— 争议列表；</li>
 *   <li>GET  /api/arbitration/disputes/{id} —— 争议详情（含双方证据与已有裁决）；</li>
 *   <li>POST /api/arbitration/disputes/{id}/decide —— 裁决：RUNNER / PUBLISHER / SPLIT。</li>
 * </ul>
 *
 * <p>SPLIT 必须带 runnerAmountCents（判给跑腿的税前金额），且严格位于 (0, 托管总额)；
 * 金额非法返回 ARBITRATION_SPLIT_INVALID，不会默认按某个方向处理。</p>
 */
@RestController
@RequestMapping("/api/arbitration")
public class ArbitrationController {

    private final DisputeQueryService queryService;
    private final ArbitrateErrandService arbitrateService;
    private final ActorRolePolicy rolePolicy;
    private final AdminAuditService audit;

    public ArbitrationController(DisputeQueryService queryService,
                                 ArbitrateErrandService arbitrateService,
                                 ActorRolePolicy rolePolicy,
                                 AdminAuditService audit) {
        this.queryService = queryService;
        this.arbitrateService = arbitrateService;
        this.rolePolicy = rolePolicy;
        this.audit = audit;
    }

    @GetMapping("/disputes")
    public Result<List<Map<String, Object>>> list(@RequestParam(required = false) String status,
                                                  @RequestParam(defaultValue = "20") int size) {
        String mapped = status == null ? "ALL"
                : ("DECIDED".equalsIgnoreCase(status) ? "RESOLVED" : status);
        return Result.ok(queryService.list(mapped, size, CurrentUser.get()).stream()
                .map(DisputeViewMapper::flatView)
                .toList());
    }

    @GetMapping("/disputes/{disputeId}")
    public Result<Map<String, Object>> detail(@PathVariable long disputeId) {
        return Result.ok(DisputeViewMapper.fullView(
                queryService.byDisputeId(disputeId, CurrentUser.get())));
    }

    /** runnerAmountCents 用 Object 接收，兼容数字/字符串（雪花金额不存在，但保持与前端口径一致）。 */
    public record DecideRequest(String favor, Object runnerAmountCents, String reason) {
    }

    @PostMapping("/disputes/{disputeId}/decide")
    public Result<Map<String, Object>> decide(@PathVariable long disputeId,
                                              @RequestBody(required = false) DecideRequest req) {
        long actor = CurrentUser.get();
        rolePolicy.requireArbitratorOrAdmin(actor);
        if (req == null || req.favor() == null || req.favor().isBlank()) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "favor 必填（RUNNER/PUBLISHER/SPLIT）");
        }
        ArbitrationFavor favor = ArbitrationFavor.fromWire(req.favor());
        Long runnerAmountCents = toCents(req.runnerAmountCents());
        var result = arbitrateService.decideByDisputeId(
                disputeId, favor, runnerAmountCents, req.reason(), actor);
        if (result != ArbitrateErrandService.Result.ALREADY_DONE) {
            audit.record(actor, "ARBITRATION_DECIDE", "DISPUTE", disputeId,
                    Map.of("favor", favor.name(), "result", result.name(),
                            "runnerAmountCents", runnerAmountCents == null ? "" : runnerAmountCents,
                            "reason", req.reason() == null ? "" : req.reason()));
        }
        if (result == ArbitrateErrandService.Result.CONFLICT) {
            return Result.fail(ErrorCode.SETTLE_CONFLICT, Map.of("result", result.name()));
        }
        Map<String, Object> data = new LinkedHashMap<>(
                DisputeViewMapper.fullView(queryService.byDisputeId(disputeId, actor)));
        data.put("result", result.name());
        return Result.ok(data);
    }

    private static Long toCents(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.longValue();
        }
        String text = String.valueOf(raw).strip();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new BizException(ErrorCode.ARBITRATION_SPLIT_INVALID,
                    "runnerAmountCents 非法: " + raw);
        }
    }
}
