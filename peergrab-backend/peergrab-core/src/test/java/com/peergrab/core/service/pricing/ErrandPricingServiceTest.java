package com.peergrab.core.service.pricing;

import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.model.pricing.CampusBuilding;
import com.peergrab.core.model.pricing.PricingRule;
import com.peergrab.core.model.pricing.Quote;
import com.peergrab.core.repository.pricing.CampusBuildingRepository;
import com.peergrab.core.repository.pricing.PricingRuleRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ErrandPricingServiceTest {

    private static final long CAMPUS = 1L;
    private static final double LAT = 45.75;
    private static final double LNG = 126.68;

    private final Map<Long, CampusBuilding> buildings = new LinkedHashMap<>();
    private PricingRule rule;
    private ErrandPricingService service;

    @BeforeEach
    void setUp() {
        buildings.put(5101L, new CampusBuilding(5101L, CAMPUS, "图书馆", LAT, LNG, 6, true));
        buildings.put(5102L, new CampusBuilding(5102L, CAMPUS, "1号教学楼", LAT, LNG, 5, true));
        buildings.put(5103L, new CampusBuilding(5103L, 2L, "别校区楼", LAT, LNG, 7, true));
        buildings.put(5104L, new CampusBuilding(5104L, CAMPUS, "已停用楼", LAT, LNG, 3, false));
        rule = new PricingRule(5201L, CAMPUS, ErrandType.DELIVERY, 200, 100, 50, 200, 2000, true);

        CampusBuildingRepository buildingRepository = new CampusBuildingRepository(org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class), 0) {
            @Override
            public List<CampusBuilding> listByCampus(long campusId) {
                return buildings.values().stream().filter(b -> b.campusId() == campusId).toList();
            }

            @Override
            public Optional<CampusBuilding> findById(long buildingId) {
                return Optional.ofNullable(buildings.get(buildingId));
            }
        };
        PricingRuleRepository ruleRepository = new PricingRuleRepository() {
            @Override
            public Optional<PricingRule> findActive(long campusId, ErrandType errandType) {
                return campusId == rule.campusId() && errandType == rule.errandType()
                        ? Optional.of(rule) : Optional.empty();
            }
        };
        service = new ErrandPricingService(buildingRepository, ruleRepository);
    }

    private ErrandPricingService.Command command(Long pickup, Long delivery,
                                               Integer pickupFloor, Integer deliveryFloor) {
        return new ErrandPricingService.Command(CAMPUS, ErrandType.DELIVERY,
                pickup == null ? 0 : pickup, delivery == null ? 0 : delivery,
                pickupFloor, deliveryFloor);
    }

    @Test
    @DisplayName("同校区楼栋产出完整报价与楼栋快照")
    void quote_returns_breakdown_and_buildings() {
        ErrandPricingService.Quoted quoted = service.quote(command(5101L, 5102L, 1, 3));

        Quote quote = quoted.quote();
        assertEquals(5101L, quoted.pickupBuilding().id());
        assertEquals(5102L, quoted.deliveryBuilding().id());
        assertEquals(300, quote.feeCents(), "200 + 0km + (3-1)*50");
        assertEquals(0, quote.distanceMeters());
        assertEquals(0, quote.billableKm());
        assertEquals(5201L, quote.pricingRuleId());
    }

    @Test
    @DisplayName("楼栋不存在 / 已停用 / 跨校区 → INVALID_BUILDING")
    void invalid_building_is_rejected() {
        assertEquals(ErrorCode.INVALID_BUILDING,
                assertThrows(BizException.class,
                        () -> service.quote(command(9999L, 5102L, 1, 1))).code());
        assertEquals(ErrorCode.INVALID_BUILDING,
                assertThrows(BizException.class,
                        () -> service.quote(command(5104L, 5102L, 1, 1))).code());
        assertEquals(ErrorCode.INVALID_BUILDING,
                assertThrows(BizException.class,
                        () -> service.quote(command(5103L, 5102L, 1, 1))).code());
    }

    @Test
    @DisplayName("缺少楼栋报价 → QUOTE_REQUIRED")
    void missing_building_requires_quote() {
        assertEquals(ErrorCode.QUOTE_REQUIRED,
                assertThrows(BizException.class,
                        () -> service.quote(command(null, 5102L, 1, 1))).code());
    }

    @Test
    @DisplayName("规则缺失 → PRICING_RULE_NOT_FOUND")
    void missing_rule_is_reported() {
        ErrandPricingService noRule = new ErrandPricingService(
                new CampusBuildingRepository(org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class), 0) {
                    @Override
                    public List<CampusBuilding> listByCampus(long campusId) {
                        return List.of();
                    }

                    @Override
                    public Optional<CampusBuilding> findById(long buildingId) {
                        return Optional.of(new CampusBuilding(buildingId, CAMPUS,
                                "楼" + buildingId, LAT, LNG, 6, true));
                    }
                },
                new PricingRuleRepository() {
                    @Override
                    public Optional<PricingRule> findActive(long campusId, ErrandType errandType) {
                        return Optional.empty();
                    }
                });
        assertEquals(ErrorCode.PRICING_RULE_NOT_FOUND,
                assertThrows(BizException.class,
                        () -> noRule.quote(command(5101L, 5102L, 1, 1))).code());
    }

    @Test
    @DisplayName("楼层越界 → INVALID_ARGUMENT")
    void invalid_floor_is_rejected() {
        assertEquals(ErrorCode.INVALID_ARGUMENT,
                assertThrows(BizException.class,
                        () -> service.quote(command(5101L, 5102L, 1, 6))).code());
        assertEquals(ErrorCode.INVALID_ARGUMENT,
                assertThrows(BizException.class,
                        () -> service.quote(command(5101L, 5102L, 7, 1))).code());
    }

    @Test
    @DisplayName("楼栋下拉只返回启用楼栋")
    void building_list_filters_inactive() {
        assertEquals(java.util.Set.of("1号教学楼", "图书馆"),
                service.buildings(CAMPUS).stream().map(CampusBuilding::name)
                        .collect(java.util.stream.Collectors.toSet()));
    }
}
