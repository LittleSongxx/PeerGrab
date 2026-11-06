package com.peergrab.domain.pricing.ports;

import com.peergrab.domain.errand.model.ErrandType;
import com.peergrab.domain.pricing.model.PricingRule;

import java.util.Optional;

/** 计价规则读端口：一个校区 + 一个任务类型对应一条生效规则。 */
public interface PricingRulePort {

    Optional<PricingRule> findActive(long campusId, ErrandType errandType);
}
