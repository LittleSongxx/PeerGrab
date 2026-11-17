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
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.pricing.CampusBuilding;
import com.peergrab.core.repository.pricing.CampusBuildingRepository;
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

    private final PublishErrandService publishUseCase;
    private final GrabErrandService grabUseCase;
    private final ConfirmErrandService confirmUseCase;
    private final PickUpErrandService pickUpUseCase;
    private final DeliverErrandService deliverUseCase;
    private final SettleErrandService settleUseCase;
    private final RefundErrandService refundUseCase;
    private final DisputeErrandService disputeUseCase;
    private final ArbitrateErrandService arbitrateUseCase;
    private final ErrandQueryService queryUseCase;
    private final ErrandDetailService detailUseCase;
    private final ErrandActionResolver actionResolver;
    private final ErrandRepository errandRepository;
    private final GrabRequestService grabRequestUseCase;
    private final ReviewsQueryService reviewUseCase;
    private final CampusBuildingRepository campusBuildingPort;
    private final ObjectMapper objectMapper;
    private final Timer grabSuccessTimer;
    private final Timer grabSlotFullTimer;
    private final Timer grabConflictTimer;
    private final Timer grabRateLimitedTimer;
    private final Timer grabOtherTimer;
    private final Timer grabErrorTimer;

    public ErrandController(PublishErrandService publishUseCase,
                            GrabErrandService grabUseCase,
                            ConfirmErrandService confirmUseCase,
                            PickUpErrandService pickUpUseCase,
                            DeliverErrandService deliverUseCase,
                            SettleErrandService settleUseCase,
                            RefundErrandService refundUseCase,
                            DisputeErrandService disputeUseCase,
                            ArbitrateErrandService arbitrateUseCase,
                            ErrandQueryService queryUseCase,
                            ErrandDetailService detailUseCase,
                            ErrandActionResolver actionResolver,
                            ErrandRepository errandRepository,
                            GrabRequestService grabRequestUseCase,
                            ReviewsQueryService reviewUseCase,
                            CampusBuildingRepository campusBuildingPort,
                            ObjectMapper objectMapper,
                            MeterRegistry meterRegistry) {
        this.publishUseCase = publishUseCase;
        this.grabUseCase = grabUseCase;
        this.confirmUseCase = confirmUseCase;
        this.pickUpUseCase = pickUpUseCase;
        this.deliverUseCase = deliverUseCase;
        this.settleUseCase = settleUseCase;
        this.refundUseCase = refundUseCase;
        this.disputeUseCase = disputeUseCase;
        this.arbitrateUseCase = arbitrateUseCase;
        this.queryUseCase = queryUseCase;
        this.detailUseCase = detailUseCase;
        this.actionResolver = actionResolver;
        this.errandRepository = errandRepository;
        this.grabRequestUseCase = grabRequestUseCase;
        this.reviewUseCase = reviewUseCase;
        this.campusBuildingPort = campusBuildingPort;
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
        PublishErrandService.Result result = publishUseCase.publish(cmd);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("errandId", result.errandId());
        data.put("status", result.status().name());
        data.put("frozenCents", result.frozenCents());
        data.put("quote", result.quote() == null
                ? null : PricingController.quotedView(result.quote()));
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
        Map<Long, CampusBuilding> buildingIndex = buildingIndex(campusId);
        if (cursor != null) {
            var cursorPage = queryUseCase.listByCursor(campusId, status, cursor, size);
            return Result.ok(Map.of(
                    "items", cursorPage.items().stream()
                            .map(e -> toCard(e, viewer, roles, buildingIndex)).toList(),
                    "nextCursor", cursorPage.nextCursor() == null ? "" : cursorPage.nextCursor()));
        }
        return Result.ok(queryUseCase.list(campusId, status, page, size).stream()
                .map(e -> toCard(e, viewer, roles, buildingIndex))
                .toList());
    }

    /** 我的任务：我发布的 / 我抢的 */
    @GetMapping("/mine")
    public Result<List<Map<String, Object>>> mine(@RequestParam(defaultValue = "PUBLISHED_BY_ME") String role,
                                                  @RequestParam(defaultValue = "0") int page,
                                                  @RequestParam(defaultValue = "20") int size) {
        long userId = CurrentUser.get();
        List<Errand> list = "GRABBED_BY_ME".equals(role)
                ? queryUseCase.myGrabbed(userId, page, size)
                : queryUseCase.myPublished(userId, page, size);
        Map<Long, CampusBuilding> buildingIndex = buildingIndexFor(list);
        Set<Role> roles = CurrentUser.roles();
        return Result.ok(list.stream().map(e -> toCard(e, userId, roles, buildingIndex)).toList());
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
        var cachedJson = detailUseCase.detailJson(errandId);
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
                    CurrentUser.roles());
            card.put("role", resolved.role());
            card.put("availableActions", resolved.actions());
            decorateLocation(card);
            var review = reviewUseCase.reviewOf(errandId, viewer);
            card.put("hasReviewed", review.isPresent());
            review.ifPresent(r -> card.put("myReview", ReviewController.reviewView(r)));
            return Result.ok(card);
        } catch (JsonProcessingException | RuntimeException e) {
            // A malformed/old cache entry must not break task details.
            return errandRepository.findById(errandId)
                    .map(errand -> Result.ok(toCard(errand, viewer, CurrentUser.roles(),
                            buildingIndex(errand.campusId()))))
                    .orElseGet(() -> Result.fail(ErrorCode.ERRAND_NOT_FOUND));
        }
    }

    /** 状态时间线（事件溯源的展示面） */
    @GetMapping("/{errandId}/timeline")
    public Result<List<Map<String, Object>>> timeline(@PathVariable long errandId) {
        CurrentUser.get();
        return Result.ok(queryUseCase.statusLog(errandId).stream()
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
            GrabErrandService.Result result = grabUseCase.grab(cmd);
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
        return respondGrabRequest(grabRequestUseCase.grab(errandId, CurrentUser.get(), requestId, expectedRound));
    }

    /** 用原 requestId 查询抢单结果：202/网络失败后的恢复入口。 */
    @GetMapping("/{errandId}/grab-requests/{requestId}")
    public ResponseEntity<Result<GrabRequestService.Result>> grabRequest(@PathVariable long errandId,
                                                                         @PathVariable String requestId) {
        return respondGrabRequest(grabRequestUseCase.query(errandId, CurrentUser.get(), requestId));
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
        confirmUseCase.confirm(new ConfirmErrandService.Command(errandId, CurrentUser.get()));
        return Result.ok(null);
    }

    @PostMapping("/{errandId}/pickup")
    public Result<Void> pickup(@PathVariable long errandId) {
        pickUpUseCase.pickUp(errandId, CurrentUser.get());
        return Result.ok(null);
    }

    @PostMapping("/{errandId}/deliver")
    public Result<Void> deliver(@PathVariable long errandId) {
        deliverUseCase.deliver(errandId, CurrentUser.get());
        return Result.ok(null);
    }

    @PostMapping("/{errandId}/settle")
    public Result<Map<String, Object>> settle(@PathVariable long errandId) {
        var r = settleUseCase.settle(errandId, CurrentUser.get());
        if (r == SettleErrandService.Result.CONFLICT) {
            return Result.fail(ErrorCode.SETTLE_CONFLICT, Map.of("result", r.name()));
        }
        return Result.ok(Map.of("result", r.name()));
    }

    @PostMapping("/{errandId}/cancel")
    public Result<Map<String, Object>> cancel(@PathVariable long errandId) {
        var r = refundUseCase.cancelAndRefund(errandId, CurrentUser.get());
        if (r == RefundErrandService.Result.CONFLICT) {
            return Result.fail(ErrorCode.REFUND_CONFLICT, Map.of("result", r.name()));
        }
        return Result.ok(Map.of("result", r.name()));
    }

    @PostMapping("/{errandId}/dispute")
    public Result<Void> dispute(@PathVariable long errandId) {
        disputeUseCase.raise(errandId, CurrentUser.get());
        return Result.ok(null);
    }

    public record ArbitrateRequest(String favor) {}

    @PostMapping("/{errandId}/arbitrate")
    public Result<Map<String, Object>> arbitrate(@PathVariable long errandId,
                                                 @RequestBody ArbitrateRequest req) {
        // 资金裁决方向必须严格解析：非法/缺失 favor 直接拒绝，绝不默认判给任一方。
        var favor = ArbitrationFavor.fromWire(req == null ? null : req.favor());
        var r = arbitrateUseCase.arbitrate(errandId, favor, CurrentUser.get());
        if (r == ArbitrateErrandService.Result.CONFLICT) {
            return Result.fail(ErrorCode.SETTLE_CONFLICT, Map.of("result", r.name()));
        }
        return Result.ok(Map.of("result", r.name()));
    }

    // ───────────────────────── 位置/报价展示辅助 ─────────────────────────

    private Map<Long, CampusBuilding> buildingIndex(long campusId) {
        Map<Long, CampusBuilding> index = new LinkedHashMap<>();
        for (CampusBuilding building : campusBuildingPort.listByCampus(campusId)) {
            index.put(building.id(), building);
        }
        return index;
    }

    private Map<Long, CampusBuilding> buildingIndexFor(List<Errand> errands) {
        Map<Long, CampusBuilding> index = new LinkedHashMap<>();
        for (Errand errand : errands) {

            for (CampusBuilding building : campusBuildingPort.listByCampus(errand.campusId())) {
                index.putIfAbsent(building.id(), building);
            }
        }
        return index;
    }

    /** 缓存详情里只有 id：按当前楼栋配置补名称与报价展示块。 */
    private void decorateLocation(Map<String, Object> card) {
        Map<Long, CampusBuilding> index = new LinkedHashMap<>();
        for (String key : List.of("pickupBuildingId", "deliveryBuildingId")) {
            Long buildingId = toLong(card.get(key));
            if (buildingId != null) {
                campusBuildingPort.findById(buildingId)
                        .ifPresent(building -> index.put(building.id(), building));
            }
        }
        applyBuildingNames(card, index);
        applyQuoteView(card);
    }

    private void applyBuildingNames(Map<String, Object> card, Map<Long, CampusBuilding> index) {
        if (index == null || index.isEmpty()) {
            return;
        }
        Long pickupId = toLong(card.get("pickupBuildingId"));
        if (pickupId != null && index.containsKey(pickupId)) {
            card.put("pickupBuildingName", index.get(pickupId).name());
                card.put("pickupBuilding", Map.of("id", String.valueOf(index.get(pickupId).id()), "name", index.get(pickupId).name()));
        }
        Long deliveryId = toLong(card.get("deliveryBuildingId"));
        if (deliveryId != null && index.containsKey(deliveryId)) {
            card.put("deliveryBuildingName", index.get(deliveryId).name());
                card.put("deliveryBuilding", Map.of("id", String.valueOf(index.get(deliveryId).id()), "name", index.get(deliveryId).name()));
        }
    }

    /** 报价展示块：金额/距离/规则来自任务上的发布快照，不重新计算。 */
    private void applyQuoteView(Map<String, Object> card) {
        Long feeCents = toLong(card.get("quotedFeeCents"));
        if (feeCents == null) {
            return;
        }
        Integer distanceMeters = toInt(card.get("distanceMeters"));
        Map<String, Object> quote = new LinkedHashMap<>();
        quote.put("feeCents", feeCents);
        quote.put("distanceMeters", distanceMeters);
        quote.put("billableKm", distanceMeters == null
                ? null : (int) Math.ceil(distanceMeters / 1000.0));
        quote.put("pricingRuleId", toLong(card.get("pricingRuleId")));
        quote.put("pickupBuildingId", toLong(card.get("pickupBuildingId")));
        quote.put("deliveryBuildingId", toLong(card.get("deliveryBuildingId")));
        quote.put("pickupFloor", toInt(card.get("pickupFloor")));
        quote.put("deliveryFloor", toInt(card.get("deliveryFloor")));
        card.put("quote", quote);
            quote.put("rewardCents", feeCents);
            quote.put("totalCents", feeCents);
            quote.put("platformFeeCents", 0);
            quote.put("commissionCents", Math.round(feeCents * 0.05));
            quote.put("distanceText", distanceMeters == null ? null : distanceMeters + " 米");
            quote.put("lines", List.of());
            card.put("distanceText", distanceMeters == null ? null : distanceMeters + " 米");
        card.put("quote", quote);
    }

    /** 统一的任务卡片：列表与详情共用，保证 availableActions/位置/报价处处一致 */
    private Map<String, Object> toCard(Errand e, long viewer, Set<Role> roles,
                                       Map<Long, CampusBuilding> buildingIndex) {
        var resolved = actionResolver.resolve(e, viewer, roles);
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("id", e.id());
        card.put("title", e.title());
        card.put("status", e.status().name());
        card.put("type", e.type().name());
        card.put("rewardCents", e.reward().cents());
        card.put("slotTotal", e.slotTotal());
        card.put("slotTaken", e.slotTaken());
        card.put("publisherId", e.publisherId());
        card.put("grabberId", e.grabberId() == null ? -1L : e.grabberId());
        card.put("round", e.round());
        card.put("pickupBuildingId", e.pickupBuildingId());
        card.put("deliveryBuildingId", e.deliveryBuildingId());
        card.put("pickupFloor", e.pickupFloor());
        card.put("deliveryFloor", e.deliveryFloor());
        card.put("distanceMeters", e.distanceMeters());
        card.put("quotedFeeCents", e.quotedFeeCents());
        card.put("pricingRuleId", e.pricingRuleId());
        card.put("role", resolved.role());
        card.put("availableActions", resolved.actions());
        applyBuildingNames(card, buildingIndex);
        applyQuoteView(card);
        return card;
    }

    private static Long toLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer toInt(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
