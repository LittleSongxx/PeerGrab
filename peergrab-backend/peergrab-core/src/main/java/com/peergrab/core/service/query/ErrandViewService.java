package com.peergrab.core.service.query;

import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.pricing.CampusBuilding;
import com.peergrab.core.model.pricing.Quote;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.repository.pricing.CampusBuildingRepository;
import com.peergrab.core.service.pricing.ErrandPricingService;
import com.peergrab.core.service.trade.CommissionCalculator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Task display joins; viewer-specific actions are never stored in the shared cache. */
@Service
public class ErrandViewService {
    private final ErrandRepository errands;
    private final CampusBuildingRepository campusBuildings;
    private final ErrandActionResolver actionResolver;
    private final double commissionRate;

    public ErrandViewService(ErrandRepository errands, CampusBuildingRepository buildings,
                             ErrandActionResolver actionResolver,
                             @Value("${peergrab.settle.commission-rate:0.05}") double commissionRate) {
        this.errands = errands;
        this.campusBuildings = buildings;
        this.actionResolver = actionResolver;
        this.commissionRate = CommissionCalculator.requireValidRate(commissionRate);
    }

    public Optional<Map<String, Object>> findCard(long errandId, long viewer, Set<Role> roles) {
        return errands.findById(errandId)
                .map(errand -> toCard(errand, viewer, roles, buildingIndex(errand.campusId())));
    }

    public Map<Long, CampusBuilding> buildingIndex(long campusId) {
        Map<Long, CampusBuilding> index = new LinkedHashMap<>();
        for (CampusBuilding building : campusBuildings.listByCampus(campusId)) {
            index.put(building.id(), building);
        }
        return index;
    }

    public Map<Long, CampusBuilding> buildingIndexFor(List<Errand> errands) {
        Map<Long, CampusBuilding> index = new LinkedHashMap<>();
        for (Errand errand : errands) {
            for (CampusBuilding building : campusBuildings.listByCampus(errand.campusId())) {
                index.putIfAbsent(building.id(), building);
            }
        }
        return index;
    }

    /** 缓存详情里只有 id：按当前楼栋配置补名称与报价展示块。 */
    public void decorateLocation(Map<String, Object> card) {
        Map<Long, CampusBuilding> index = new LinkedHashMap<>();
        for (String key : List.of("pickupBuildingId", "deliveryBuildingId")) {
            Long buildingId = toLong(card.get(key));
            if (buildingId != null) {
                campusBuildings.findById(buildingId)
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

    /** 金额/距离/规则读取发布快照，展示佣金按当前配置估算；实际过账以流水为准。 */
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
        quote.put("rewardCents", feeCents);
        quote.put("totalCents", feeCents);
        quote.put("platformFeeCents", 0);
        quote.put("commissionCents", CommissionCalculator.commissionCents(feeCents, commissionRate));
        quote.put("distanceText", distanceMeters == null ? null : distanceMeters + " 米");
        quote.put("lines", List.of());
        card.put("distanceText", distanceMeters == null ? null : distanceMeters + " 米");
        card.put("quote", quote);
    }

    /** 统一的任务卡片：列表与详情共用，保证 availableActions/位置/报价处处一致 */
    public Map<String, Object> toCard(Errand e, long viewer, Set<Role> roles,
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
        card.put("confirmDeadlineAt", e.confirmDeadlineAt() == null ? null : e.confirmDeadlineAt().toString());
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

    /** 发布前报价与发布响应共用，展示佣金复用结算费率和舍入规则。 */
    public Map<String, Object> quotedView(ErrandPricingService.Quoted quoted) {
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
        view.put("commissionCents", String.valueOf(CommissionCalculator.commissionCents(fee, commissionRate)));
        view.put("distanceText", quote.distanceMeters() < 1000
                ? quote.distanceMeters() + "m"
                : String.format(java.util.Locale.ROOT, "%.1fkm", quote.distanceMeters() / 1000.0));
        view.put("lines", List.of());
        return view;
    }

    public static Map<String, Object> buildingView(CampusBuilding building) {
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
