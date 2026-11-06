package com.peergrab.domain.pricing.model;

/**
 * 校区楼栋：距离计价的地理基准点。
 *
 * <p>楼栋坐标由运营维护（迁移 V5 种子数据），发布与报价只读取，不在运行期修改。
 * {@code floors} 同时是楼层合法性上限：送达楼层不能超过楼栋层数。</p>
 */
public record CampusBuilding(long id, long campusId, String name,
                             double lat, double lng, int floors, boolean active) {

    public CampusBuilding {
        if (id <= 0) {
            throw new IllegalArgumentException("楼栋 ID 必须为正数: " + id);
        }
        if (campusId <= 0) {
            throw new IllegalArgumentException("楼栋必须属于某个校区: campusId=" + campusId);
        }
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("楼栋名称不能为空");
        }
        if (lat < -90.0 || lat > 90.0) {
            throw new IllegalArgumentException("纬度非法: " + lat);
        }
        if (lng < -180.0 || lng > 180.0) {
            throw new IllegalArgumentException("经度非法: " + lng);
        }
        if (floors < 1 || floors > 100) {
            throw new IllegalArgumentException("楼层层数必须在 1..100: " + floors);
        }
    }
}
