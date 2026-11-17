package com.peergrab.core.support.pricing;

import com.peergrab.core.model.pricing.CampusBuilding;
import com.peergrab.core.model.pricing.PricingRule;
import com.peergrab.core.model.pricing.Quote;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;

/**
 * 距离计价的唯一实现（纯函数，无框架依赖）。
 *
 * <pre>
 * 计费公里数 = ceil(直线距离米 / 1000)
 * 原始费用   = 起步价 + 计费公里数 × 每公里单价 + max(0, 送达楼层 - 1) × 每层单价
 * 最终费用   = clamp(原始费用, minFeeCents, maxFeeCents)
 * </pre>
 *
 * <p>距离用 Haversine 公式算球面直线距离，不调用地图服务：校区内楼栋间距离
 * 是确定性的，服务端自己算才能保证"客户端改不了价"。取件楼层只做合法性校验，
 * 不计费（计费语义是"送上门要爬几层"）。</p>
 */
public final class PricingCalculator {

    private static final double EARTH_RADIUS_METERS = 6_371_000.0;

    private PricingCalculator() {
    }

    public static Quote quote(PricingRule rule, CampusBuilding pickup, int pickupFloor,
                              CampusBuilding delivery, int deliveryFloor) {
        if (rule == null || pickup == null || delivery == null) {
            throw new BizException(ErrorCode.PRICING_RULE_NOT_FOUND, "缺少计价规则或楼栋");
        }
        if (pickup.campusId() != delivery.campusId()
                || rule.campusId() != pickup.campusId()) {
            throw new BizException(ErrorCode.INVALID_BUILDING,
                    "取件楼栋/送达楼栋/计价规则必须属于同一校区");
        }
        validateFloor(pickup, pickupFloor, "取件");
        validateFloor(delivery, deliveryFloor, "送达");

        int distanceMeters = haversineMeters(
                pickup.lat(), pickup.lng(), delivery.lat(), delivery.lng());
        int billableKm = (int) Math.ceil(distanceMeters / 1000.0);
        long distanceFeeCents = Math.multiplyExact((long) billableKm, rule.perKmCents());
        long floorFeeCents = Math.multiplyExact(Math.max(0, deliveryFloor - 1L), rule.perFloorCents());
        long rawFeeCents = Math.addExact(
                Math.addExact(rule.baseFeeCents(), distanceFeeCents), floorFeeCents);
        long feeCents = Math.min(Math.max(rawFeeCents, rule.minFeeCents()), rule.maxFeeCents());

        return new Quote(pickup.campusId(), rule.errandType(), rule.id(),
                pickup.id(), delivery.id(), pickupFloor, deliveryFloor,
                distanceMeters, billableKm,
                rule.baseFeeCents(), distanceFeeCents, floorFeeCents,
                feeCents, rawFeeCents < rule.minFeeCents(), rawFeeCents > rule.maxFeeCents());
    }

    /** Haversine：球面两点大圆距离，四舍五入到米。 */
    public static int haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double sinLat = Math.sin(dLat / 2.0);
        double sinLng = Math.sin(dLng / 2.0);
        double a = sinLat * sinLat
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * sinLng * sinLng;
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
        return (int) Math.round(EARTH_RADIUS_METERS * c);
    }

    private static void validateFloor(CampusBuilding building, int floor, String label) {
        if (floor < 1 || floor > building.floors()) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT,
                    label + "楼层必须在 1.." + building.floors() + " 之间: " + floor);
        }
    }
}
