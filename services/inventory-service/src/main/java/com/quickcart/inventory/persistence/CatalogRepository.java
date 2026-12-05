package com.quickcart.inventory.persistence;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.quickcart.inventory.application.CatalogEntry;

@Repository
public class CatalogRepository {

    private final JdbcTemplate jdbc;

    CatalogRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Everything about a store's products except availability, which changes too often to cache. */
    public List<CatalogEntry> findCatalog(UUID storeId) {
        return jdbc.query("""
                select p.sku, p.name, p.category, p.image_url, sp.price_minor, sp.currency
                from store_product sp join product p on p.sku = sp.sku
                where sp.store_id = ?
                order by p.category, p.name
                """, (rs, n) -> new CatalogEntry(rs.getString("sku"), rs.getString("name"), rs.getString("category"),
                rs.getString("image_url"), rs.getLong("price_minor"), rs.getString("currency")), storeId);
    }

    /** on_hand - reserved per SKU; SKUs not stocked at the store are absent from the map. */
    public Map<String, Integer> findAvailable(UUID storeId, Collection<String> skus) {
        Map<String, Integer> available = new HashMap<>();
        if (skus.isEmpty()) {
            return available;
        }
        jdbc.query("select sku, on_hand - reserved as available from store_product where store_id = ? and sku = any(?)",
                ps -> {
                    ps.setObject(1, storeId);
                    ps.setArray(2, ps.getConnection().createArrayOf("text", skus.toArray()));
                },
                rs -> {
                    available.put(rs.getString("sku"), rs.getInt("available"));
                });
        return available;
    }

    /** Applies a stock delta unless it would push on-hand below zero or below what is reserved. */
    public Optional<StockLevel> adjustOnHand(UUID storeId, String sku, int delta) {
        return jdbc.query("""
                update store_product
                   set on_hand = on_hand + ?, updated_at = now()
                 where store_id = ? and sku = ? and on_hand + ? >= reserved
                returning sku, on_hand, reserved
                """, (rs, n) -> new StockLevel(rs.getString("sku"), rs.getInt("on_hand"), rs.getInt("reserved")),
                delta, storeId, sku, delta).stream().findFirst();
    }

    public boolean isStocked(UUID storeId, String sku) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists (select 1 from store_product where store_id = ? and sku = ?)", Boolean.class, storeId, sku));
    }

    public record StockLevel(String sku, int onHand, int reserved) {
    }
}
