package com.peergrab.web.controller;

import com.peergrab.core.service.admin.AdminOpsQueryService;
import com.peergrab.web.auth.CurrentUser;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Read-only administrator operations endpoints. */
@RestController
@RequestMapping("/api/admin")
public class AdminOpsController {
    private final AdminOpsQueryService queries;

    public AdminOpsController(AdminOpsQueryService queries) {
        this.queries = queries;
    }

    @GetMapping("/recon-diffs")
    public Result<Map<String, Object>> reconDiffs(@RequestParam(defaultValue = "50") int size) {
        return Result.ok(queries.reconDiffs(CurrentUser.get(), size));
    }

    @GetMapping("/outbox")
    public Result<Map<String, Object>> outbox() {
        return Result.ok(queries.outbox(CurrentUser.get()));
    }

    @GetMapping("/audit")
    public Result<Map<String, Object>> audit(@RequestParam(defaultValue = "50") int size) {
        return Result.ok(queries.audit(CurrentUser.get(), size));
    }
}
