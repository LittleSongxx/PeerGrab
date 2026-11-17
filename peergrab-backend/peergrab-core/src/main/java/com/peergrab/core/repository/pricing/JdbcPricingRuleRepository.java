package com.peergrab.core.repository.pricing;

import com.peergrab.core.repository.pricing.PricingRuleRepository;

import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.model.pricing.PricingRule;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/** 计价规则只读仓储（V5 pricing_rule）；一个校区 + 任务类型至多一条生效规则。 */
@Repository
public class JdbcPricingRuleRepository implements PricingRuleRepository {

    private static final RowMapper<PricingRule> MAPPER = (rs, n) -> new PricingRule(
            rs.getLong("id"),
            rs.getLong("campus_id"),
            ErrandType.valueOf(rs.getString("errand_type")),
            rs.getLong("base_fee_cents"),
            rs.getLong("per_km_cents"),
            rs.getLong("per_floor_cents"),
            rs.getLong("min_fee_cents"),
            rs.getLong("max_fee_cents"),
            rs.getInt("active") == 1);

    private final JdbcTemplate jdbc;

    public JdbcPricingRuleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<PricingRule> findActive(long campusId, ErrandType errandType) {
        if (campusId <= 0 || errandType == null) {
            return Optional.empty();
        }
        return jdbc.query("""
                SELECT * FROM pricing_rule
                 WHERE campus_id = ? AND errand_type = ? AND active = 1
                 LIMIT 1
                """, MAPPER, campusId, errandType.name()).stream().findFirst();
    }
}
