package com.peergrab.domain.pricing.ports;

import com.peergrab.domain.pricing.model.CampusBuilding;

import java.util.List;
import java.util.Optional;

/** 楼栋读端口：报价与广场展示用，只读。 */
public interface CampusBuildingPort {

    /** 校区全部楼栋（含停用项，调用方自行过滤）；按名称排序，便于下拉框稳定展示。 */
    List<CampusBuilding> listByCampus(long campusId);

    /** 按主键读取（历史任务展示可读到已停用楼栋）。 */
    Optional<CampusBuilding> findById(long buildingId);
}
