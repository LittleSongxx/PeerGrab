package com.peergrab.core.service.query;

import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.model.pricing.CampusBuilding;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.repository.pricing.CampusBuildingRepository;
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
    private final CampusBuildingRepository campusBuildingPort;
    private final ErrandActionResolver actionResolver;

    public ErrandViewService(ErrandRepository errands, CampusBuildingRepository buildings,
                             ErrandActionResolver actionResolver) {
        this.errands = errands;
        this.campusBuildingPort = buildings;
        this.actionResolver = actionResolver;
    }

    public Optional<Map<String, Object>> findCard(long errandId, long viewer, Set<Role> roles) {
        return errands.findById(errandId)
                .map(errand -> toCard(errand, viewer, roles, buildingIndex(errand.campusId())));
    }

    public Map<Long, CampusBuilding> buildingIndex(long campusId) {
        Map<Long, CampusBuilding> index = new LinkedHashMap<>();
        for (CampusBuilding building : campusBuildingPort.listByCampus(campusId)) {
            index.put(building.id(), building);
        }
        return index;
    }

    public Map<Long, CampusBuilding> buildingIndexFor(List<Errand> errands) {
        Map<Long, CampusBuilding> index = new LinkedHashMap<>();
        for (Errand errand : errands) {

            for (CampusBuilding building : campusBuildingPort.listByCampus(errand.campusId())) {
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
