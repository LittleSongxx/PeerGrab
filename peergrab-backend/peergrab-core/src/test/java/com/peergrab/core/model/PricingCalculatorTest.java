package com.peergrab.core.model;

import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.support.pricing.PricingCalculator;
import com.peergrab.core.model.pricing.CampusBuilding;
import com.peergrab.core.model.pricing.PricingRule;
import com.peergrab.core.model.pricing.Quote;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PricingCalculatorTest {

    private static final double LAT = 45.75;
    private static final double LNG = 126.68;

    private static CampusBuilding building(long id, double lat, double lng, int floors) {
        return new CampusBuilding(id, 1L, "B" + id, lat, lng, floors, true);
    }

    private static CampusBuilding building(long id, long campusId, double lat, double lng, int floors) {
        return new CampusBuilding(id, campusId, "B" + id, lat, lng, floors, true);
    }

    private static PricingRule rule(long base, long perKm, long perFloor, long min, long max) {
        return new PricingRule(5201L, 1L, ErrandType.DELIVERY, base, perKm, perFloor, min, max, true);
    }

    @Test
    @DisplayName("Haversine：0.01 经度差 ≈ 1.1km")
    void haversine_distance_is_reasonable() {
        int meters = PricingCalculator.haversineMeters(LAT, LNG, LAT, LNG + 0.01);
        assertTrue(meters > 700 && meters < 800,
                "45.75 纬度处 0.01 经度差应约 780m，实际=" + meters);
        assertEquals(0, PricingCalculator.haversineMeters(LAT, LNG, LAT, LNG));
    }

    @Test
    @DisplayName("计价 = 起步价 + ceil(米/1000)*每公里 + (送达楼层-1)*每层")
    void fee_formula_sums_three_segments() {
        CampusBuilding pickup = building(5101, LAT, LNG, 6);
        CampusBuilding delivery = building(5103, LAT, LNG + 0.01, 7);
        PricingRule rule = rule(200, 100, 50, 200, 2000);

        Quote quote = PricingCalculator.quote(rule, pickup, 1, delivery, 3);

        assertEquals(1, quote.billableKm(), "780m 应向上取整为 1 公里");
        assertEquals(100, quote.distanceFeeCents());
        assertEquals(100, quote.floorFeeCents(), "(3-1)*50");
        assertEquals(400, quote.feeCents(), "200 + 100 + 100");
        assertFalse(quote.clampedToMin());
        assertFalse(quote.clampedToMax());
        assertEquals(5101L, quote.pickupBuildingId());
        assertEquals(5103L, quote.deliveryBuildingId());
    }

    @Test
    @DisplayName("取件楼层不计费，只校验合法性")
    void pickup_floor_does_not_add_fee_but_is_validated() {
        CampusBuilding pickup = building(5101, LAT, LNG, 6);
        CampusBuilding delivery = building(5102, LAT, LNG, 5);
        PricingRule rule = rule(200, 100, 50, 200, 2000);

        Quote ground = PricingCalculator.quote(rule, pickup, 1, delivery, 1);
        Quote highPickup = PricingCalculator.quote(rule, pickup, 6, delivery, 1);
        assertEquals(ground.feeCents(), highPickup.feeCents());

        BizException error = assertThrows(BizException.class,
                () -> PricingCalculator.quote(rule, pickup, 7, delivery, 1));
        assertEquals(ErrorCode.INVALID_ARGUMENT, error.code());
    }

    @Test
    @DisplayName("送达楼层超过楼栋层数被拒绝")
    void delivery_floor_above_building_floors_is_rejected() {
        CampusBuilding pickup = building(5101, LAT, LNG, 6);
        CampusBuilding delivery = building(5102, LAT, LNG, 5);
        BizException error = assertThrows(BizException.class,
                () -> PricingCalculator.quote(rule(200, 100, 50, 200, 2000),
                        pickup, 1, delivery, 6));
        assertEquals(ErrorCode.INVALID_ARGUMENT, error.code());
    }

    @Test
    @DisplayName("低于下限按 min 收，高于上限按 max 收，并标记 clamp 方向")
    void fee_is_clamped_into_min_and_max() {
        CampusBuilding pickup = building(5101, LAT, LNG, 6);
        CampusBuilding delivery = building(5102, LAT, LNG, 5);

        Quote low = PricingCalculator.quote(rule(100, 0, 0, 500, 2000), pickup, 1, delivery, 1);
        assertEquals(500, low.feeCents());
        assertTrue(low.clampedToMin());
        assertFalse(low.clampedToMax());

        // 不同坐标让距离至少 1 个计费公里，10 万一公里把原始费用顶到上限
        CampusBuilding far = building(5105, LAT, LNG + 0.01, 3);
        Quote high = PricingCalculator.quote(rule(100, 100_000, 0, 200, 300), pickup, 1, far, 1);
        assertEquals(300, high.feeCents());
        assertTrue(high.clampedToMax());
        assertFalse(high.clampedToMin());
    }

    @Test
    @DisplayName("跨校区楼栋/规则不能一起计价")
    void cross_campus_buildings_are_rejected() {
        CampusBuilding pickup = building(5101, 1L, LAT, LNG, 6);
        CampusBuilding delivery = building(5102, 2L, LAT, LNG, 5);
        BizException error = assertThrows(BizException.class,
                () -> PricingCalculator.quote(rule(200, 100, 50, 200, 2000),
                        pickup, 1, delivery, 1));
        assertEquals(ErrorCode.INVALID_BUILDING, error.code());
    }

    @Test
    @DisplayName("计价规则自身约束在构造期校验")
    void pricing_rule_rejects_inverted_bounds() {
        assertThrows(IllegalArgumentException.class,
                () -> new PricingRule(1, 1, ErrandType.DELIVERY, 100, 100, 0, 500, 200, true));
        assertThrows(IllegalArgumentException.class,
                () -> new PricingRule(1, 1, ErrandType.DELIVERY, -1, 100, 0, 100, 200, true));
    }
}
