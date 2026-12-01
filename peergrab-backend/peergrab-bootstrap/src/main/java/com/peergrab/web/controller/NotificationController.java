package com.peergrab.web.controller;

import com.peergrab.core.service.query.NotificationQueryService;
import com.peergrab.web.auth.CurrentUser;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/notifications")
public class NotificationController {

    private final NotificationQueryService queryService;

    public NotificationController(NotificationQueryService queryService) {
        this.queryService = queryService;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list(@RequestParam(defaultValue = "0") int page,
                                                  @RequestParam(defaultValue = "20") int size) {
        long userId = CurrentUser.get();
        return Result.ok(queryService.list(userId, page, size).stream()
                .map(v -> Map.<String, Object>of(
                        "id", v.id(), "errandId", v.errandId(), "type", v.type(),
                        "content", v.content(), "time", v.time().toString(),
                        "read", v.read()))
                .toList());
    }

    @GetMapping("/unread")
    public Result<Map<String, Object>> unread() {
        return Result.ok(Map.of("count", queryService.unread(CurrentUser.get())));
    }

    @PostMapping("/{notificationId}/read")
    public Result<Void> markRead(@PathVariable long notificationId) {
        queryService.markRead(CurrentUser.get(), notificationId);
        return Result.ok(null);
    }
}
