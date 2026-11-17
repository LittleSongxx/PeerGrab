package com.peergrab.presentation;

import com.peergrab.application.usecase.dispute.DisputeQueryUseCase;
import com.peergrab.application.usecase.security.ActorRolePolicy;
import com.peergrab.presentation.auth.CurrentUser;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 管理员争议只读视图（前端 admin tab 别名）。
 *
 * <p>与 /api/arbitration/disputes 返回同一套数据，但强制 ADMIN 角色：
 * ADMIN 可查看争议与证据用于治理/客服，但裁决动作仍只属于 ARBITRATOR
 * （Admin 不能 decide，避免“运营既当运动员又当裁判”）。</p>
 */
@RestController
@RequestMapping("/api/admin/disputes")
public class AdminDisputeController {

    private final DisputeQueryUseCase queryUseCase;
    private final ActorRolePolicy rolePolicy;

    public AdminDisputeController(DisputeQueryUseCase queryUseCase,
                                  ActorRolePolicy rolePolicy) {
        this.queryUseCase = queryUseCase;
        this.rolePolicy = rolePolicy;
    }

    @GetMapping
    public Result<Map<String, Object>> list(@RequestParam(required = false) String status,
                                            @RequestParam(defaultValue = "20") int size) {
        long actor = CurrentUser.get();
        rolePolicy.requireAdmin(actor);
        String mapped = status == null ? "ALL"
                : ("DECIDED".equalsIgnoreCase(status) ? "RESOLVED" : status);
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("items", queryUseCase.list(mapped, size, actor).stream()
                .map(DisputeViewMapper::flatView)
                .toList());
        data.put("status", mapped);
        data.put("nextCursor", "");
        return Result.ok(data);
    }

    @GetMapping("/{disputeId}")
    public Result<Map<String, Object>> detail(@PathVariable long disputeId) {
        long actor = CurrentUser.get();
        rolePolicy.requireAdmin(actor);
        return Result.ok(DisputeViewMapper.fullView(
                queryUseCase.byDisputeId(disputeId, actor)));
    }
}
