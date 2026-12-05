package com.quickcart.inventory.persistence;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.quickcart.inventory.domain.GeoPoint;
import com.quickcart.inventory.domain.Store;

@Repository
public class StoreRepository {

    private final JdbcTemplate jdbc;

    StoreRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Store> findAll() {
        return jdbc.query("select id, name, lat, lng, service_radius_m, active from store order by name",
                (rs, n) -> new Store(rs.getObject("id", java.util.UUID.class), rs.getString("name"),
                        new GeoPoint(rs.getDouble("lat"), rs.getDouble("lng")),
                        rs.getInt("service_radius_m"), rs.getBoolean("active")));
    }
}
