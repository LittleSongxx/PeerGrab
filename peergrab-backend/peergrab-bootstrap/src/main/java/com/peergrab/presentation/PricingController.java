package com.peergrab.presentation;

import com.peergrab.application.usecase.pricing.QuoteErrandUseCase;
import com.peergrab.domain.errand.model.ErrandType;
import com.peergrab.domain.pricing.model.CampusBuilding;
import com.peergrab.domain.pricing.model.Quote;
import com.peergrab.presentation.auth.CurrentUser;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 校区楼栋与报价接口：
 *   GET  /api/campus/{campusId}/buildings —— 发布页楼栋下拉（只返回启用楼栋）；
 *   POST /api/errands/quote               —— 发布前实时报价，返回完整费用分解。
 *
 * <p>报价由服务端计算，发布时若带楼栋会重新报价并以服务端金额托管，
 * 因此这里的响应只用于前端展示"大概多少钱"，不作为资金依据。</p>
 */
@RestController
@RequestMapping("/api")
public class PricingController {

    private static final double DISPLAY_COMMISSION_RATE = 0.05;

    private final QuoteErrandUseCase quoteUseCase;

    public PricingController(QuoteErrandUseCase quoteUseCase) {
        this.quoteUseCase = quoteUseCase;
    }

    public record QuoteRequest(Long campusId, ErrandType type,
                               Long pickupBuildingId, Long deliveryBuildingId,
                               Integer pickupFloor, Integer deliveryFloor) {
    }

    @GetMapping("/campus/{campusId}/buildings")
    public Result<List<Map<String, Object>>> buildings(@PathVariable long campusId) {
        CurrentUser.get();
        return Result.ok(quoteUseCase.buildings(campusId).stream()
                .map(PricingController::buildingView)
                .toList());
    }

    @PostMapping("/errands/quote")
    public Result<Map<String, Object>> quote(@RequestBody(required = false) QuoteRequest req) {
        CurrentUser.get();
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "报价请求不能为空");
        }
        long campusId = req.campusId() == null ? 1L : req.campusId();
        ErrandType type = req.type() == null ? ErrandType.DELIVERY : req.type();
        if (req.pickupBuildingId() == null || req.deliveryBuildingId() == null) {
            throw new BizException(ErrorCode.QUOTE_REQUIRED, "取件楼栋与送达楼栋必须同时提供");
        }
        QuoteErrandUseCase.Quoted quoted = quoteUseCase.quote(new QuoteErrandUseCase.Command(
                campusId, type, req.pickupBuildingId(), req.deliveryBuildingId(),
                req.pickupFloor(), req.deliveryFloor()));
        return Result.ok(quotedView(quoted));
    }

    static Map<String, Object> quotedView(QuoteErrandUseCase.Quoted quoted) {
        Quote quote = quoted.quote();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("campusId", String.valueOf(quote.campusId()));
        view.put("errandType", quote.errandType().name());
        view.put("pickupBuilding", buildingView(quoted.pickupBuilding()));
        view.put("deliveryBuilding", buildingView(quoted.deliveryBuilding()));
        view.put("pickupFloor", quote.pickupFloor());
        view.put("deliveryFloor", quote.deliveryFloor());
        view.put("distanceMeters", quote.distanceMeters());
        view.put("billableKm", quote.billableKm());
        view.put("baseFeeCents", String.valueOf(quote.baseFeeCents()));
        view.put("distanceFeeCents", String.valueOf(quote.distanceFeeCents()));
        view.put("floorFeeCents", String.valueOf(quote.floorFeeCents()));
        view.put("feeCents", String.valueOf(quote.feeCents()));
        view.put("clampedToMin", quote.clampedToMin());
        view.put("clampedToMax", quote.clampedToMax());
        view.put("pricingRuleId", String.valueOf(quote.pricingRuleId()));
        // 前端 Phase 9 契约别名：把服务端单一 fee 拆成“悬赏/合计/佣金”，
        // 费用分项只在发布/报价响应展示，不参与资金计算。
        long fee = quote.feeCents();
        view.put("rewardCents", String.valueOf(fee));
        view.put("totalCents", String.valueOf(fee));
        view.put("platformFeeCents", "0");
        view.put("commissionCents", String.valueOf(Math.round(fee * DISPLAY_COMMISSION_RATE)));
        view.put("distanceText", quote.distanceMeters() < 1000
                ? quote.distanceMeters() + "m"
                : String.format(java.util.Locale.ROOT, "%.1fkm", quote.distanceMeters() / 1000.0));
        view.put("lines", List.of());
        return view;
    }

    private static Map<String, Object> buildingView(CampusBuilding building) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", String.valueOf(building.id()));
        view.put("campusId", String.valueOf(building.campusId()));
        view.put("name", building.name());
        view.put("lat", building.lat());
        view.put("lng", building.lng());
        view.put("floors", building.floors());
        return view;
    }
}
