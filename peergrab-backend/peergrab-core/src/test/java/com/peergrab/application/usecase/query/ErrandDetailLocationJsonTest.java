package com.peergrab.application.usecase.query;

import com.peergrab.domain.errand.model.Errand;
import com.peergrab.domain.errand.model.ErrandStatus;
import com.peergrab.domain.errand.model.ErrandType;
import com.peergrab.shared.Money;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 详情缓存 JSON 必须带上位置/报价快照，否则广场与详情页拿不到楼栋/距离/报价。 */
class ErrandDetailLocationJsonTest {

    @Test
    @DisplayName("带楼栋任务的详情 JSON 含楼栋/楼层/距离/报价/规则")
    void detail_json_carries_location_and_quote_snapshot() {
        Errand errand = Errand.rehydrate(42L, 1L, 1001L, ErrandType.DELIVERY, "带楼栋任务",
                Money.ofCents(250), 1, null, ErrandStatus.PUBLISHED, 0, 0, 1L,
                null, null, null, null, 0,
                5101L, 5102L, 1, 2, 0, 5201L, 250L);

        String json = GetErrandDetailUseCase.toDetailJson(errand);

        assertTrue(json.contains("\"pickupBuildingId\":5101"), json);
        assertTrue(json.contains("\"deliveryBuildingId\":5102"), json);
        assertTrue(json.contains("\"pickupFloor\":1"), json);
        assertTrue(json.contains("\"deliveryFloor\":2"), json);
        assertTrue(json.contains("\"distanceMeters\":0"), json);
        assertTrue(json.contains("\"quotedFeeCents\":250"), json);
        assertTrue(json.contains("\"pricingRuleId\":5201"), json);
    }

    @Test
    @DisplayName("legacy 任务的详情 JSON 位置字段为 null，不伪造 0")
    void legacy_detail_json_keeps_null_location() {
        Errand errand = Errand.rehydrate(43L, 1L, 1001L, ErrandType.DELIVERY, "legacy",
                Money.ofCents(300), 1, null, ErrandStatus.PUBLISHED, 0, 0, 1L,
                null, null, null, null, 0);

        String json = GetErrandDetailUseCase.toDetailJson(errand);

        assertFalse(errand.hasLocation());
        assertTrue(json.contains("\"pickupBuildingId\":null"), json);
        assertTrue(json.contains("\"quotedFeeCents\":null"), json);
    }
}
