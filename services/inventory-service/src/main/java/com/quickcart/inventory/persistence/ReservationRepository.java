package com.quickcart.inventory.persistence;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.quickcart.contracts.LineItem;
import com.quickcart.inventory.domain.ReservationStatus;

/** Explicit SQL for the hot path (ADR-0004). Every method runs inside the caller's transaction. */
@Repository
public class ReservationRepository {

    private final JdbcTemplate jdbc;

    ReservationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The whole reservation algorithm in one statement: the UPDATE takes the row lock, and under
     * READ COMMITTED Postgres re-evaluates the WHERE against the latest committed row before
     * applying it, so the availability check and the increment cannot be separated.
     */
    public boolean tryReserve(UUID storeId, String sku, int quantity) {
        return jdbc.update("""
                update store_product
                   set reserved = reserved + ?, updated_at = now()
                 where store_id = ? and sku = ? and on_hand - reserved >= ?
                """, quantity, storeId, sku, quantity) == 1;
    }

    /** Non-locking check, used only to report which SKUs were short after a failed reservation. */
    public List<String> findUnavailable(UUID storeId, List<LineItem> lines) {
        List<String> unavailable = new ArrayList<>();
        for (LineItem line : lines) {
            Integer available = jdbc.query("select on_hand - reserved from store_product where store_id = ? and sku = ?",
                    rs -> rs.next() ? rs.getInt(1) : null, storeId, line.sku());
            if (available == null || available < line.quantity()) {
                unavailable.add(line.sku());
            }
        }
        return unavailable;
    }

    /** Inserts a HELD reservation; the unique order_id makes a concurrent duplicate fail here. */
    public Instant insertHeld(UUID id, UUID orderId, UUID storeId, int holdSeconds, List<LineItem> lines) {
        Instant expiresAt = jdbc.queryForObject("""
                insert into reservation (id, order_id, store_id, status, expires_at)
                values (?, ?, ?, 'HELD', now() + make_interval(secs => ?))
                returning expires_at
                """, (rs, n) -> rs.getObject(1, java.time.OffsetDateTime.class).toInstant(), id, orderId, storeId, holdSeconds);
        for (LineItem line : lines) {
            jdbc.update("insert into reservation_line (reservation_id, sku, quantity) values (?, ?, ?)",
                    id, line.sku(), line.quantity());
        }
        return expiresAt;
    }

    public Optional<Reservation> findByOrderId(UUID orderId) {
        return jdbc.query("select id, order_id, store_id, status, expires_at from reservation where order_id = ?",
                (rs, n) -> new Reservation(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                        rs.getObject("store_id", UUID.class), ReservationStatus.valueOf(rs.getString("status")),
                        Optional.ofNullable(rs.getObject("expires_at", java.time.OffsetDateTime.class))
                                .map(java.time.OffsetDateTime::toInstant).orElse(null)),
                orderId).stream().findFirst();
    }

    /**
     * Moves the order's reservation from one of {@code from} to {@code to} and returns it, or empty
     * if it was in another state. The row lock makes this the arbiter between racing transitions.
     */
    public Optional<Reservation> transition(UUID orderId, List<ReservationStatus> from, ReservationStatus to) {
        return jdbc.query("""
                update reservation
                   set status = ?, expires_at = case when ? = 'HELD' then expires_at end, updated_at = now()
                 where order_id = ? and status = any(?)
                returning id, order_id, store_id, status, expires_at
                """,
                ps -> {
                    ps.setString(1, to.name());
                    ps.setString(2, to.name());
                    ps.setObject(3, orderId);
                    ps.setArray(4, ps.getConnection().createArrayOf("text", from.stream().map(Enum::name).toArray()));
                },
                (rs, n) -> new Reservation(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                        rs.getObject("store_id", UUID.class), ReservationStatus.valueOf(rs.getString("status")), null))
                .stream().findFirst();
    }

    /** Lines in SKU order: release and commit lock stock rows in the same order as reserve. */
    public List<LineItem> lines(UUID reservationId) {
        return jdbc.query("select sku, quantity from reservation_line where reservation_id = ? order by sku",
                (rs, n) -> new LineItem(rs.getString("sku"), rs.getInt("quantity")), reservationId);
    }

    public void releaseStock(UUID storeId, List<LineItem> lines) {
        for (LineItem line : lines) {
            jdbc.update("update store_product set reserved = reserved - ?, updated_at = now() where store_id = ? and sku = ?",
                    line.quantity(), storeId, line.sku());
        }
    }

    public void commitStock(UUID storeId, List<LineItem> lines) {
        for (LineItem line : lines) {
            jdbc.update("""
                    update store_product
                       set on_hand = on_hand - ?, reserved = reserved - ?, updated_at = now()
                     where store_id = ? and sku = ?
                    """, line.quantity(), line.quantity(), storeId, line.sku());
        }
    }

    /** Claims expired holds; SKIP LOCKED lets several instances run the job without blocking each other. */
    public List<Reservation> lockExpired(int limit) {
        return jdbc.query("""
                select id, order_id, store_id, status, expires_at from reservation
                 where status = 'HELD' and expires_at < now()
                 order by expires_at
                 limit ?
                 for update skip locked
                """, (rs, n) -> new Reservation(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                rs.getObject("store_id", UUID.class), ReservationStatus.HELD, null), limit);
    }

    public void setStatus(UUID reservationId, ReservationStatus status) {
        jdbc.update("update reservation set status = ?, expires_at = null, updated_at = now() where id = ?",
                status.name(), reservationId);
    }

    public record Reservation(UUID id, UUID orderId, UUID storeId, ReservationStatus status, Instant expiresAt) {
    }
}
