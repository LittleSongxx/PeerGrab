package com.peergrab.core.repository.pricing;

import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.model.pricing.PricingRule;

import java.util.Optional;

/** 计价规则读端口：一个校区 + 一个任务类型对应一条生效规则。 */
public interface PricingRuleRepository {

    Optional<PricingRule> findActive(long campusId, ErrandType errandType);
}
