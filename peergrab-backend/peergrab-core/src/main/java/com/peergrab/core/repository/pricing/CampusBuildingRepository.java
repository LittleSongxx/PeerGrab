package com.peergrab.core.repository.pricing;

import com.peergrab.core.repository.pricing.CampusBuildingRepository;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.peergrab.core.model.pricing.CampusBuilding;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** 校区楼栋只读仓储（V5 campus_building）。 */
@Repository
public class CampusBuildingRepository {

    private static final RowMapper<CampusBuilding> MAPPER = (rs, n) -> new CampusBuilding(
            rs.getLong("id"),
            rs.getLong("campus_id"),
            rs.getString("name"),
            rs.getDouble("lat"),
            rs.getDouble("lng"),
            rs.getInt("floors"),
            rs.getInt("active") == 1);

    private final JdbcTemplate jdbc;
    private final Cache<Long, List<CampusBuilding>> campusCache;

    public CampusBuildingRepository(JdbcTemplate jdbc,
                                        @Value("${peergrab.pricing.building-cache-ms:60000}") long cacheMillis) {
        this.jdbc = jdbc;
        long ttl = Math.max(0, cacheMillis);
        this.campusCache = ttl == 0 ? null : Caffeine.newBuilder()
                .maximumSize(128)
                .expireAfterWrite(Duration.ofMillis(ttl))
                .build();
    }

    public List<CampusBuilding> listByCampus(long campusId) {
        if (campusCache == null) return loadCampus(campusId);
        return campusCache.get(campusId, this::loadCampus);
    }

    private List<CampusBuilding> loadCampus(long campusId) {
        return List.copyOf(jdbc.query("""
                SELECT id, campus_id, name, lat, lng, floors, active
                  FROM campus_building
                 WHERE campus_id = ?
                 ORDER BY name, id
                """, MAPPER, campusId));
    }

    public Optional<CampusBuilding> findById(long buildingId) {
        return jdbc.query("""
                SELECT id, campus_id, name, lat, lng, floors, active
                  FROM campus_building
                 WHERE id = ?
                """, MAPPER, buildingId).stream().findFirst();
    }
}
