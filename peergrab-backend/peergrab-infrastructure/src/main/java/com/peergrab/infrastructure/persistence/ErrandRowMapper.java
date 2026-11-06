package com.peergrab.infrastructure.persistence;

import com.peergrab.domain.errand.model.Errand;
import com.peergrab.domain.errand.model.ErrandStatus;
import com.peergrab.domain.errand.model.ErrandType;
import com.peergrab.shared.Money;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Errand 行映射的唯一实现：写仓储与读模型共用，避免两边字段漂移。
 * 新增的位置/报价列（V5）允许为 NULL（legacy 任务），读取时保持 null 语义。
 */
final class ErrandRowMapper implements RowMapper<Errand> {

    static final ErrandRowMapper INSTANCE = new ErrandRowMapper();

    private ErrandRowMapper() {
    }

    @Override
    public Errand mapRow(ResultSet rs, int rowNum) throws SQLException {
        return Errand.rehydrate(
                rs.getLong("id"),
                rs.getLong("campus_id"),
                rs.getLong("publisher_id"),
                ErrandType.valueOf(rs.getString("type")),
                rs.getString("title"),
                Money.ofCents(rs.getLong("reward_amount")),
                rs.getInt("slot_total"),
                nullableLong(rs, "grabber_id"),
                ErrandStatus.valueOf(rs.getString("status")),
                rs.getInt("slot_taken"),
                rs.getInt("round"),
                rs.getLong("version"),
                toInstant(rs, "locked_at"),
                toInstant(rs, "delivered_at"),
                toInstant(rs, "confirm_deadline_at"),
                toInstant(rs, "auto_settle_deadline_at"),
                rs.getInt("transfer_count"),
                nullableLong(rs, "pickup_building_id"),
                nullableLong(rs, "delivery_building_id"),
                nullableInt(rs, "pickup_floor"),
                nullableInt(rs, "delivery_floor"),
                nullableInt(rs, "distance_meters"),
                nullableLong(rs, "pricing_rule_id"),
                nullableLong(rs, "quoted_fee_cents"));
    }

    private static java.time.Instant toInstant(ResultSet rs, String column) throws SQLException {
        java.sql.Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        Object value = rs.getObject(column);
        return value == null ? null : rs.getLong(column);
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        Object value = rs.getObject(column);
        return value == null ? null : rs.getInt(column);
    }
}
