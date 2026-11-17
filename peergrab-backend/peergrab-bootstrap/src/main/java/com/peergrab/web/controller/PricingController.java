package com.peergrab.web.controller;

import com.peergrab.core.service.pricing.ErrandPricingService;
import com.peergrab.core.service.query.ErrandViewService;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.web.auth.CurrentUser;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.*;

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

    private final ErrandPricingService quoteService;
    private final ErrandViewService views;

    public PricingController(ErrandPricingService quoteService, ErrandViewService views) {
        this.quoteService = quoteService;
        this.views = views;
    }

    public record QuoteRequest(Long campusId, ErrandType type,
                               Long pickupBuildingId, Long deliveryBuildingId,
                               Integer pickupFloor, Integer deliveryFloor) {
    }

    @GetMapping("/campus/{campusId}/buildings")
    public Result<List<Map<String, Object>>> buildings(@PathVariable long campusId) {
        CurrentUser.get();
        return Result.ok(quoteService.buildings(campusId).stream()
                .map(ErrandViewService::buildingView)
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
        ErrandPricingService.Quoted quoted = quoteService.quote(new ErrandPricingService.Command(
                campusId, type, req.pickupBuildingId(), req.deliveryBuildingId(),
                req.pickupFloor(), req.deliveryFloor()));
        return Result.ok(views.quotedView(quoted));
    }

}
