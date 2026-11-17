package com.peergrab.core.service.pricing;

import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.support.pricing.PricingCalculator;
import com.peergrab.core.model.pricing.CampusBuilding;
import com.peergrab.core.model.pricing.PricingRule;
import com.peergrab.core.model.pricing.Quote;
import com.peergrab.core.repository.pricing.CampusBuildingRepository;
import com.peergrab.core.repository.pricing.PricingRuleRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 服务端报价用例：楼栋校验 + 距离计算 + 规则计价。
 *
 * <p>报价是唯一的金额来源——发布带楼栋时必须用它算出的费用托管，
 * 客户端请求里的 rewardCents 只对 legacy（无楼栋）发布生效。
 * 校验顺序：楼栋存在且启用 → 同校区 → 楼层合法 → 规则存在 → 计价。</p>
 */
@Service
public class ErrandPricingService {

    private final CampusBuildingRepository buildings;
    private final PricingRuleRepository pricingRules;

    public ErrandPricingService(CampusBuildingRepository buildings, PricingRuleRepository pricingRules) {
        this.buildings = buildings;
        this.pricingRules = pricingRules;
    }

    public record Command(long campusId, ErrandType errandType,
                          long pickupBuildingId, long deliveryBuildingId,
                          Integer pickupFloor, Integer deliveryFloor) {
    }

    /** 报价 + 参与计价的楼栋快照（presentation 需要楼栋名称与坐标做展示）。 */
    public record Quoted(Quote quote, CampusBuilding pickupBuilding, CampusBuilding deliveryBuilding) {
    }

    public Quoted quote(Command cmd) {
        if (cmd == null || cmd.campusId() <= 0 || cmd.errandType() == null) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "报价缺少校区或任务类型");
        }
        if (cmd.pickupBuildingId() <= 0 || cmd.deliveryBuildingId() <= 0) {
            throw new BizException(ErrorCode.QUOTE_REQUIRED, "报价必须同时提供取件楼栋与送达楼栋");
        }
        CampusBuilding pickup = requireActiveBuilding(cmd.pickupBuildingId(), cmd.campusId(), "取件");
        CampusBuilding delivery = requireActiveBuilding(cmd.deliveryBuildingId(), cmd.campusId(), "送达");
        int pickupFloor = cmd.pickupFloor() == null ? 1 : cmd.pickupFloor();
        int deliveryFloor = cmd.deliveryFloor() == null ? 1 : cmd.deliveryFloor();

        PricingRule rule = pricingRules.findActive(cmd.campusId(), cmd.errandType())
                .orElseThrow(() -> new BizException(ErrorCode.PRICING_RULE_NOT_FOUND,
                        "campusId=" + cmd.campusId() + " type=" + cmd.errandType()));
        Quote quote = PricingCalculator.quote(rule, pickup, pickupFloor, delivery, deliveryFloor);
        return new Quoted(quote, pickup, delivery);
    }

    /** 校区楼栋下拉：只返回启用中的楼栋。 */
    public List<CampusBuilding> buildings(long campusId) {
        if (campusId <= 0) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "校区 ID 必须为正数");
        }
        return buildings.listByCampus(campusId).stream()
                .filter(CampusBuilding::active)
                .toList();
    }

    private CampusBuilding requireActiveBuilding(long buildingId, long campusId, String label) {
        CampusBuilding building = buildings.findById(buildingId)
                .orElseThrow(() -> new BizException(ErrorCode.INVALID_BUILDING,
                        label + "楼栋不存在: " + buildingId));
        if (!building.active()) {
            throw new BizException(ErrorCode.INVALID_BUILDING,
                    label + "楼栋已停用: " + buildingId);
        }
        if (building.campusId() != campusId) {
            throw new BizException(ErrorCode.INVALID_BUILDING,
                    label + "楼栋不属于该校区: building.campusId=" + building.campusId()
                            + " request.campusId=" + campusId);
        }
        return building;
    }
}
