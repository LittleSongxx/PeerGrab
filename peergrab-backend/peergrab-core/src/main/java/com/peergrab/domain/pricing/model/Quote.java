package com.peergrab.domain.pricing.model;

import com.peergrab.domain.errand.model.ErrandType;

/**
 * 服务端报价快照：一次报价的完整分解，发布时以 {@code feeCents} 作为托管金额。
 *
 * <p>报价是服务端事实，客户端提交的金额不参与资金计算；发布成功后
 * {@code distanceMeters/pricingRuleId/quotedFeeCents} 会随任务一起持久化，
 * 后续详情与广场展示都读这份快照，不会因规则调整而漂移。</p>
 */
public record Quote(long campusId, ErrandType errandType, long pricingRuleId,
                    long pickupBuildingId, long deliveryBuildingId,
                    int pickupFloor, int deliveryFloor,
                    int distanceMeters, int billableKm,
                    long baseFeeCents, long distanceFeeCents, long floorFeeCents,
                    long feeCents, boolean clampedToMin, boolean clampedToMax) {

    public Quote {
        if (campusId <= 0 || pricingRuleId <= 0
                || pickupBuildingId <= 0 || deliveryBuildingId <= 0) {
            throw new IllegalArgumentException("报价必须关联校区、规则与取送楼栋");
        }
        if (errandType == null) {
            throw new IllegalArgumentException("报价必须绑定任务类型");
        }
        if (pickupFloor < 1 || deliveryFloor < 1) {
            throw new IllegalArgumentException("楼层必须从 1 开始");
        }
        if (distanceMeters < 0 || billableKm < 0) {
            throw new IllegalArgumentException("距离不能为负");
        }
        if (baseFeeCents < 0 || distanceFeeCents < 0 || floorFeeCents < 0 || feeCents < 0) {
            throw new IllegalArgumentException("报价金额不能为负");
        }
    }
}
