package com.peergrab.web.controller;

import com.peergrab.core.service.trade.ArbitrateErrandService;
import com.peergrab.core.service.trade.ConfirmErrandService;
import com.peergrab.core.service.trade.DeliverErrandService;
import com.peergrab.core.service.trade.DisputeErrandService;
import com.peergrab.core.service.trade.GrabErrandService;
import com.peergrab.core.service.trade.GrabRequestService;
import com.peergrab.core.service.trade.PickUpErrandService;
import com.peergrab.core.service.trade.PublishErrandService;
import com.peergrab.core.service.trade.RefundErrandService;
import com.peergrab.core.service.trade.SettleErrandService;

import com.peergrab.core.service.query.ErrandActionResolver;
import com.peergrab.core.service.query.ErrandDetailService;
import com.peergrab.core.service.query.ErrandQueryService;
import com.peergrab.core.service.review.ReviewsQueryService;
import com.peergrab.core.model.errand.ArbitrationFavor;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.service.query.ErrandViewService;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.pricing.CampusBuilding;
import com.peergrab.web.auth.CurrentUser;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 任务接口：发布 / 列表 / 详情 / 全部生命周期操作。
 *
 * 身份不再从 X-User-Id 裸取，而是从 AuthInterceptor 解析出的 CurrentUser 拿。
 * 前端渲染的操作按钮由详情接口的 availableActions 驱动（见 ErrandActionResolver），
 * 前端不实现第二份状态机。
 *
 * 位置/报价展示：详情缓存里只存身份无关字段（楼栋 id/楼层/距离/报价），
 * 楼栋名称、myReview/hasReviewed 每请求现算——凡是与请求者或当前配置相关的
 * 派生数据都不进共享缓存。
 */
@RestController
@RequestMapping("/api/errands")
public class ErrandController {

    private final PublishErrandService publishService;
    private final GrabErrandService grabService;
    private final ConfirmErrandService confirmService;
    private final PickUpErrandService pickUpService;
    private final DeliverErrandService deliverService;
    private final SettleErrandService settleService;
    private final RefundErrandService refundService;
    private final DisputeErrandService disputeService;
    private final ArbitrateErrandService arbitrateService;
    private final ErrandQueryService queryService;
    private final ErrandDetailService detailService;
    private final ErrandActionResolver actionResolver;
    private final ErrandViewService views;
    private final GrabRequestService grabRequestService;
    private final ReviewsQueryService reviewService;
    private final ObjectMapper objectMapper;
    private final Timer grabSuccessTimer;
    private final Timer grabSlotFullTimer;
    private final Timer grabConflictTimer;
    private final Timer grabRateLimitedTimer;
    private final Timer grabOtherTimer;
    private final Timer grabErrorTimer;

    public ErrandController(PublishErrandService publishService,
                            GrabErrandService grabService,
                            ConfirmErrandService confirmService,
                            PickUpErrandService pickUpService,
                            DeliverErrandService deliverService,
                            SettleErrandService settleService,
                            RefundErrandService refundService,
                            DisputeErrandService disputeService,
                            ArbitrateErrandService arbitrateService,
                            ErrandQueryService queryService,
                            ErrandDetailService detailService,
                            ErrandActionResolver actionResolver,
                            ErrandViewService views,
                            GrabRequestService grabRequestService,
                            ReviewsQueryService reviewService,
                            ObjectMapper objectMapper,
                            MeterRegistry meterRegistry) {
        this.publishService = publishService;
        this.grabService = grabService;
        this.confirmService = confirmService;
        this.pickUpService = pickUpService;
        this.deliverService = deliverService;
        this.settleService = settleService;
        this.refundService = refundService;
        this.disputeService = disputeService;
        this.arbitrateService = arbitrateService;
        this.queryService = queryService;
        this.detailService = detailService;
        this.actionResolver = actionResolver;
        this.views = views;
        this.grabRequestService = grabRequestService;
        this.reviewService = reviewService;
        this.objectMapper = objectMapper;
        this.grabSuccessTimer = grabTimer(meterRegistry, "success");
        this.grabSlotFullTimer = grabTimer(meterRegistry, "slot_full");
        this.grabConflictTimer = grabTimer(meterRegistry, "conflict");
        this.grabRateLimitedTimer = grabTimer(meterRegistry, "rate_limited");
        this.grabOtherTimer = grabTimer(meterRegistry, "other");
        this.grabErrorTimer = grabTimer(meterRegistry, "error");
    }

    private static Timer grabTimer(MeterRegistry registry, String outcome) {
        return Timer.builder("peergrab.grab.usecase")
                .description("Grab use case duration after authentication, grouped by bounded outcome")
                .tag("outcome", outcome)
                .publishPercentileHistogram()
                .register(registry);
    }

    /** 发布请求：带取送楼栋时 rewardCents 被忽略，金额以服务端报价为准。 */
    public record PublishRequest(Long campusId, ErrandType type, String title,
                                 Long rewardCents, Integer slotTotal,
                                 Long pickupBuildingId, Long deliveryBuildingId,
                                 Integer pickupFloor, Integer deliveryFloor) {
    }

    @PostMapping
    public Result<Map<String, Object>> publish(
            @RequestBody PublishRequest req,
            @RequestHeader("X-Request-Id") String requestId) {
        if (requestId.isBlank() || requestId.length() > 128) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "X-Request-Id 必须为非空且不超过 128 字符");
        }
        long userId = CurrentUser.get();
        var cmd = new PublishErrandService.Command(
                req.campusId() == null ? 1L : req.campusId(),
                userId,
                req.type() == null ? ErrandType.DELIVERY : req.type(),
                req.title(),
                req.rewardCents() == null ? 0L : req.rewardCents(),
                req.slotTotal() == null ? 1 : req.slotTotal(),
                requestId,
                req.pickupBuildingId(),
                req.deliveryBuildingId(),
                req.pickupFloor(),
                req.deliveryFloor());
        PublishErrandService.Result result = publishService.publish(cmd);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("errandId", result.errandId());
        data.put("status", result.status().name());
        data.put("frozenCents", result.frozenCents());
        data.put("quote", result.quote() == null
                ? null : views.quotedView(result.quote()));
        return Result.ok(data);
    }

    /** 任务广场：默认只看 PUBLISHED */
    @GetMapping
    public Result<Object> list(@RequestParam(defaultValue = "1") long campusId,
                               @RequestParam(required = false) String status,
                               @RequestParam(defaultValue = "0") int page,
                               @RequestParam(defaultValue = "20") int size,
                               @RequestParam(required = false) String cursor) {
        long viewer = CurrentUser.get();
        Set<Role> roles = CurrentUser.roles();
        Map<Long, CampusBuilding> buildingIndex = views.buildingIndex(campusId);
        if (cursor != null) {
            var cursorPage = queryService.listByCursor(campusId, status, cursor, size);
            return Result.ok(Map.of(
                    "items", cursorPage.items().stream()
                            .map(e -> views.toCard(e, viewer, roles, buildingIndex)).toList(),
                    "nextCursor", cursorPage.nextCursor() == null ? "" : cursorPage.nextCursor()));
        }
        return Result.ok(queryService.list(campusId, status, page, size).stream()
                .map(e -> views.toCard(e, viewer, roles, buildingIndex))
                .toList());
    }

    /** 我的任务：我发布的 / 我抢的 */
    @GetMapping("/mine")
    public Result<List<Map<String, Object>>> mine(@RequestParam(defaultValue = "PUBLISHED_BY_ME") String role,
                                                  @RequestParam(defaultValue = "0") int page,
                                                  @RequestParam(defaultValue = "20") int size) {
        long userId = CurrentUser.get();
        List<Errand> list = "GRABBED_BY_ME".equals(role)
                ? queryService.myGrabbed(userId, page, size)
                : queryService.myPublished(userId, page, size);
        Map<Long, CampusBuilding> buildingIndex = views.buildingIndexFor(list);
        Set<Role> roles = CurrentUser.roles();
        return Result.ok(list.stream().map(e -> views.toCard(e, userId, roles, buildingIndex)).toList());
    }

    /**
     * 详情：带 availableActions + 位置/报价 + 当前请求者的评价状态。
     *
     * 走缓存（P5）：任务的静态与状态字段来自 Cache Aside 链路；
     * availableActions、role、myReview/hasReviewed、楼栋名称依赖"谁在看/当前配置"，
     * 不进缓存——缓存进去会导致 A 用户看到 B 用户的按钮集合（缓存串号）。
     */
    @GetMapping("/{errandId}")
    public Result<Map<String, Object>> detail(@PathVariable long errandId) {
        long viewer = CurrentUser.get();
        var cachedJson = detailService.detailJson(errandId);
        if (cachedJson.isEmpty()) {
            return Result.fail(ErrorCode.ERRAND_NOT_FOUND);
        }
        // Shared cache stores identity-independent fields. Compute actions for this viewer
        // from those fields instead of loading the same task from MySQL on every hit.
        try {
            Map<String, Object> card = objectMapper.readValue(cachedJson.get(), new TypeReference<>() {});
            long publisherId = Long.parseLong(String.valueOf(card.get("publisherId")));
            long rawGrabberId = Long.parseLong(String.valueOf(card.get("grabberId")));
            var resolved = actionResolver.resolve(
                    ErrandStatus.valueOf(String.valueOf(card.get("status"))),
                    publisherId, rawGrabberId == -1L ? null : rawGrabberId, viewer,
                    CurrentUser.roles(), card.get("confirmDeadlineAt") instanceof String deadline
                            ? java.time.Instant.parse(deadline) : null);
            card.put("role", resolved.role());
            card.put("availableActions", resolved.actions());
            views.decorateLocation(card);
            var review = reviewService.reviewOf(errandId, viewer);
            card.put("hasReviewed", review.isPresent());
            review.ifPresent(r -> card.put("myReview", ReviewController.reviewView(r)));
            return Result.ok(card);
        } catch (JsonProcessingException | RuntimeException e) {
            // A malformed/old cache entry must not break task details.
            return views.findCard(errandId, viewer, CurrentUser.roles())
                    .map(Result::ok)
                    .orElseGet(() -> Result.fail(ErrorCode.ERRAND_NOT_FOUND));
        }
    }

    /** 状态时间线（事件溯源的展示面） */
    @GetMapping("/{errandId}/timeline")
    public Result<List<Map<String, Object>>> timeline(@PathVariable long errandId) {
        CurrentUser.get();
        return Result.ok(queryService.statusLog(errandId).stream()
                .map(c -> Map.<String, Object>of(
                        "time", c.time().toString(), "from", c.from(), "to", c.to(),
                        "round", c.round(), "operatorId", c.operatorId()))
                .toList());
    }

    /**
     * 抢单。requestId 由客户端传入做幂等，重试用同一个值。
     * 并发抢单演示时前端会同时发 N 个请求、各自带不同 requestId。
     */
    @PostMapping("/{errandId}/grab")
    public Result<GrabErrandService.Result> grab(@PathVariable long errandId,
                                                 @RequestHeader(value = "X-Request-Id", required = false) String requestId) {
        long runnerId = CurrentUser.get();
        var cmd = new GrabErrandService.Command(
                errandId, runnerId,
                requestId == null ? UUID.randomUUID().toString() : requestId,
                60);
        long started = System.nanoTime();
        Timer timer = grabErrorTimer;
        try {
            GrabErrandService.Result result = grabService.grab(cmd);
            timer = switch (result.code()) {
                case OK -> grabSuccessTimer;
                case SLOT_FULL -> grabSlotFullTimer;
                case GRAB_CONFLICT -> grabConflictTimer;
                case GRAB_RATE_LIMITED -> grabRateLimitedTimer;
                default -> grabOtherTimer;
            };
            return result.grabbed() ? Result.ok(result) : Result.fail(result.code(), result);
        } finally {
            timer.record(System.nanoTime() - started, java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }

    /**
     * 持久幂等抢单（v2）：先登记 requestId，再执行原抢单链路，返回确定结果或 202。
     * 与 v1 的 /grab 并存，便于灰度与回滚；客户端用同一 requestId 查询结果。
     */
    @PostMapping("/{errandId}/grab-v2")
    public ResponseEntity<Result<GrabRequestService.Result>> grabV2(
            @PathVariable long errandId,
            @RequestHeader(value = "X-Request-Id", required = false) String requestId,
            @RequestBody(required = false) GrabV2Request req) {
        if (requestId == null || requestId.isBlank()) {
            // 不能走 BizException：全局处理器会把业务异常映射成 HTTP 200，v2 入口缺键必须是 400。
            return ResponseEntity.badRequest()
                    .body(Result.fail(ErrorCode.INVALID_ARGUMENT, (GrabRequestService.Result) null));
        }
        int expectedRound = req == null || req.expectedRound() == null ? 0 : req.expectedRound();
        return respondGrabRequest(grabRequestService.grab(errandId, CurrentUser.get(), requestId, expectedRound));
    }

    /** 用原 requestId 查询抢单结果：202/网络失败后的恢复入口。 */
    @GetMapping("/{errandId}/grab-requests/{requestId}")
    public ResponseEntity<Result<GrabRequestService.Result>> grabRequest(@PathVariable long errandId,
                                                                         @PathVariable String requestId) {
        return respondGrabRequest(grabRequestService.query(errandId, CurrentUser.get(), requestId));
    }

    private ResponseEntity<Result<GrabRequestService.Result>> respondGrabRequest(GrabRequestService.Result r) {
        Result<GrabRequestService.Result> body = r.code() == ErrorCode.OK
                ? Result.ok(r) : Result.fail(r.code(), r);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(r.httpStatus());
        // HTTP 规范里 Retry-After 是秒；body 里的 retryAfterMillis 保留毫秒精度给前端。
        if (r.retryAfterMillis() > 0 && (r.httpStatus() == 429 || r.httpStatus() == 503)) {
            long seconds = Math.max(1, (r.retryAfterMillis() + 999) / 1000);
            builder.header("Retry-After", Long.toString(seconds));
        }
        return builder.body(body);
    }

    public record GrabV2Request(Integer expectedRound) {}

    @PostMapping("/{errandId}/confirm")
    public Result<Void> confirm(@PathVariable long errandId) {
        confirmService.confirm(new ConfirmErrandService.Command(errandId, CurrentUser.get()));
        return Result.ok(null);
    }

    @PostMapping("/{errandId}/pickup")
    public Result<Void> pickup(@PathVariable long errandId) {
        pickUpService.pickUp(errandId, CurrentUser.get());
        return Result.ok(null);
    }

    @PostMapping("/{errandId}/deliver")
    public Result<Void> deliver(@PathVariable long errandId) {
        deliverService.deliver(errandId, CurrentUser.get());
        return Result.ok(null);
    }

    @PostMapping("/{errandId}/settle")
    public Result<Map<String, Object>> settle(@PathVariable long errandId) {
        var r = settleService.settle(errandId, CurrentUser.get());
        if (r == SettleErrandService.Result.CONFLICT) {
            return Result.fail(ErrorCode.SETTLE_CONFLICT, Map.of("result", r.name()));
        }
        return Result.ok(Map.of("result", r.name()));
    }

    @PostMapping("/{errandId}/cancel")
    public Result<Map<String, Object>> cancel(@PathVariable long errandId) {
        var r = refundService.cancelAndRefund(errandId, CurrentUser.get());
        if (r == RefundErrandService.Result.CONFLICT) {
            return Result.fail(ErrorCode.REFUND_CONFLICT, Map.of("result", r.name()));
        }
        return Result.ok(Map.of("result", r.name()));
    }

    @PostMapping("/{errandId}/dispute")
    public Result<Void> dispute(@PathVariable long errandId) {
        disputeService.raise(errandId, CurrentUser.get());
        return Result.ok(null);
    }

    public record ArbitrateRequest(String favor) {}

    @PostMapping("/{errandId}/arbitrate")
    public Result<Map<String, Object>> arbitrate(@PathVariable long errandId,
                                                 @RequestBody ArbitrateRequest req) {
        // 资金裁决方向必须严格解析：非法/缺失 favor 直接拒绝，绝不默认判给任一方。
        var favor = ArbitrationFavor.fromWire(req == null ? null : req.favor());
        var r = arbitrateService.arbitrate(errandId, favor, CurrentUser.get());
        if (r == ArbitrateErrandService.Result.CONFLICT) {
            return Result.fail(ErrorCode.SETTLE_CONFLICT, Map.of("result", r.name()));
        }
        return Result.ok(Map.of("result", r.name()));
    }

    // ───────────────────────── 位置/报价展示辅助 ─────────────────────────

}
