package com.peergrab.presentation;

import com.peergrab.application.usecase.ArbitrateErrandUseCase;
import com.peergrab.application.usecase.admin.AdminAuditUseCase;
import com.peergrab.application.usecase.dispute.DisputeQueryUseCase;
import com.peergrab.application.usecase.security.ActorRolePolicy;
import com.peergrab.domain.errand.model.ArbitrationFavor;
import com.peergrab.presentation.auth.CurrentUser;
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

    private final DisputeQueryUseCase queryUseCase;
    private final ArbitrateErrandUseCase arbitrateUseCase;
    private final ActorRolePolicy rolePolicy;
    private final AdminAuditUseCase audit;

    public ArbitrationController(DisputeQueryUseCase queryUseCase,
                                 ArbitrateErrandUseCase arbitrateUseCase,
                                 ActorRolePolicy rolePolicy,
                                 AdminAuditUseCase audit) {
        this.queryUseCase = queryUseCase;
        this.arbitrateUseCase = arbitrateUseCase;
        this.rolePolicy = rolePolicy;
        this.audit = audit;
    }

    @GetMapping("/disputes")
    public Result<List<Map<String, Object>>> list(@RequestParam(required = false) String status,
                                                  @RequestParam(defaultValue = "20") int size) {
        String mapped = status == null ? "ALL"
                : ("DECIDED".equalsIgnoreCase(status) ? "RESOLVED" : status);
        return Result.ok(queryUseCase.list(mapped, size, CurrentUser.get()).stream()
                .map(DisputeViewMapper::flatView)
                .toList());
    }

    @GetMapping("/disputes/{disputeId}")
    public Result<Map<String, Object>> detail(@PathVariable long disputeId) {
        return Result.ok(DisputeViewMapper.fullView(
                queryUseCase.byDisputeId(disputeId, CurrentUser.get())));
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
        var result = arbitrateUseCase.decideByDisputeId(
                disputeId, favor, runnerAmountCents, req.reason(), actor);
        if (result != ArbitrateErrandUseCase.Result.ALREADY_DONE) {
            audit.record(actor, "ARBITRATION_DECIDE", "DISPUTE", disputeId,
                    Map.of("favor", favor.name(), "result", result.name(),
                            "runnerAmountCents", runnerAmountCents == null ? "" : runnerAmountCents,
                            "reason", req.reason() == null ? "" : req.reason()));
        }
        if (result == ArbitrateErrandUseCase.Result.CONFLICT) {
            return Result.fail(ErrorCode.SETTLE_CONFLICT, Map.of("result", result.name()));
        }
        Map<String, Object> data = new LinkedHashMap<>(
                DisputeViewMapper.fullView(queryUseCase.byDisputeId(disputeId, actor)));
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
