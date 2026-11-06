package com.peergrab.infrastructure.persistence;

import com.peergrab.domain.pricing.model.CampusBuilding;
import com.peergrab.domain.pricing.ports.CampusBuildingPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** 校区楼栋只读仓储（V5 campus_building）。 */
@Repository
public class JdbcCampusBuildingRepository implements CampusBuildingPort {

    private static final RowMapper<CampusBuilding> MAPPER = (rs, n) -> new CampusBuilding(
            rs.getLong("id"),
            rs.getLong("campus_id"),
            rs.getString("name"),
            rs.getDouble("lat"),
            rs.getDouble("lng"),
            rs.getInt("floors"),
            rs.getInt("active") == 1);

    private final JdbcTemplate jdbc;

    public JdbcCampusBuildingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<CampusBuilding> listByCampus(long campusId) {
        return jdbc.query("""
                SELECT id, campus_id, name, lat, lng, floors, active
                  FROM campus_building
                 WHERE campus_id = ?
                 ORDER BY name, id
                """, MAPPER, campusId);
    }

    @Override
    public Optional<CampusBuilding> findById(long buildingId) {
        return jdbc.query("""
                SELECT id, campus_id, name, lat, lng, floors, active
                  FROM campus_building
                 WHERE id = ?
                """, MAPPER, buildingId).stream().findFirst();
    }
}
