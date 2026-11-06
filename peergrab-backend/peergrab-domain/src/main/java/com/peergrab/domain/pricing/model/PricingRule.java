package com.peergrab.domain.pricing.model;

import com.peergrab.domain.errand.model.ErrandType;

/**
 * 校区计价规则：起步价 + 每公里单价 + 每层单价，最终金额 clamp 到 [min,max]。
 *
 * <p>金额一律整数分。规则属于运营配置，报价时只读；查找时要求 active=true，
 * 修改规则不需要改代码。范围校验放在构造器里，误配（负数、max&lt;min）在启动加载时就失败。</p>
 */
public record PricingRule(long id, long campusId, ErrandType errandType,
                          long baseFeeCents, long perKmCents, long perFloorCents,
                          long minFeeCents, long maxFeeCents, boolean active) {

    public PricingRule {
        if (id <= 0 || campusId <= 0) {
            throw new IllegalArgumentException("计价规则 ID 与校区 ID 必须为正数");
        }
        if (errandType == null) {
            throw new IllegalArgumentException("计价规则必须绑定任务类型");
        }
        if (baseFeeCents < 0 || perKmCents < 0 || perFloorCents < 0
                || minFeeCents < 0 || maxFeeCents < 0) {
            throw new IllegalArgumentException("计价金额不能为负");
        }
        if (maxFeeCents < minFeeCents) {
            throw new IllegalArgumentException(
                    "计价上限不能小于下限: min=" + minFeeCents + " max=" + maxFeeCents);
        }
    }
}
