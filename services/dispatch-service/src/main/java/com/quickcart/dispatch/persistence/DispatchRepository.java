package com.quickcart.dispatch.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.dispatch.domain.Assignment;
import com.quickcart.dispatch.domain.AssignmentStatus;
import com.quickcart.dispatch.domain.RiderStatus;

/** Explicit SQL. Every state change is a compare-and-set on status, so concurrent actions cannot both win. */
@Repository
public class DispatchRepository {

    private static final String ASSIGNMENT = """
            select id, order_id, store_id, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, status, rider_id, attempts,
                   offer_expires_at, search_deadline from assignment""";

    private final JdbcTemplate jdbc;

    DispatchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insertAssignment(UUID id, UUID orderId, UUID storeId, GeoPoint pickup, GeoPoint dropoff, Instant searchDeadline) {
        jdbc.update("""
                insert into assignment (id, order_id, store_id, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, status, search_deadline)
                values (?, ?, ?, ?, ?, ?, ?, 'SEARCHING', ?)
                """, id, orderId, storeId, pickup.lat(), pickup.lng(), dropoff.lat(), dropoff.lng(), Timestamp.from(searchDeadline));
    }

    public Optional<Assignment> findByOrderId(UUID orderId) {
        return jdbc.query(ASSIGNMENT + " where order_id = ?", DispatchRepository::map, orderId).stream().findFirst();
    }

    /** Locks the row: rider actions on one order are serialized. */
    public Optional<Assignment> lockByOrderId(UUID orderId) {
        return jdbc.query(ASSIGNMENT + " where order_id = ? for update", DispatchRepository::map, orderId).stream().findFirst();
    }

    public Optional<Assignment> findOffer(UUID riderId) {
        return jdbc.query(ASSIGNMENT + " where rider_id = ? and status = 'OFFERED' and offer_expires_at > now()",
                DispatchRepository::map, riderId).stream().findFirst();
    }

    /** The order a rider has accepted and not yet delivered (ASSIGNED or PICKED_UP), if any. */
    public Optional<Assignment> findActive(UUID riderId) {
        return jdbc.query(ASSIGNMENT + " where rider_id = ? and status in ('ASSIGNED', 'PICKED_UP') order by created_at desc limit 1",
                DispatchRepository::map, riderId).stream().findFirst();
    }

    /** Orders whose assignment is SEARCHING, oldest first. No lock: each is then handled in its own transaction. */
    public List<UUID> searchingOrders(int limit) {
        return jdbc.queryForList("select order_id from assignment where status = 'SEARCHING' order by created_at limit ?",
                UUID.class, limit);
    }

    /** Orders whose offer has expired, earliest first. No lock, as above. */
    public List<UUID> expiredOfferOrders(Instant now, int limit) {
        return jdbc.queryForList("""
                select order_id from assignment where status = 'OFFERED' and offer_expires_at <= ?
                 order by offer_expires_at limit ?
                """, UUID.class, Timestamp.from(now), limit);
    }

    /**
     * Locks the assignment if it is still in {@code status}. SKIP LOCKED: if a rider action or another job instance
     * holds it, this pass leaves it alone (empty) rather than waiting.
     */
    public Optional<Assignment> lockIfStatus(UUID orderId, AssignmentStatus status) {
        return jdbc.query(ASSIGNMENT + " where order_id = ? and status = ? for update skip locked", DispatchRepository::map,
                orderId, status.name()).stream().findFirst();
    }

    public void markOffered(UUID assignmentId, UUID riderId, Instant expiresAt) {
        jdbc.update("""
                update assignment set status = 'OFFERED', rider_id = ?, offer_expires_at = ?, attempts = attempts + 1,
                                      updated_at = now()
                 where id = ? and status = 'SEARCHING'
                """, riderId, Timestamp.from(expiresAt), assignmentId);
    }

    public boolean setAssignmentStatus(UUID assignmentId, Set<AssignmentStatus> from, AssignmentStatus to, boolean clearRider) {
        return jdbc.update(con -> {
            var ps = con.prepareStatement("""
                    update assignment set status = ?, offer_expires_at = null,
                                          rider_id = case when ? then null else rider_id end, updated_at = now()
                     where id = ? and status = any(?)
                    """);
            ps.setString(1, to.name());
            ps.setBoolean(2, clearRider);
            ps.setObject(3, assignmentId);
            ps.setArray(4, con.createArrayOf("text", from.stream().map(Enum::name).toArray()));
            return ps;
        }) == 1;
    }

    /**
     * The claim. Two assignments racing for one rider both run this; the second blocks on the row
     * lock, then re-checks status = 'AVAILABLE' against the committed row and updates nothing.
     */
    public boolean claimRider(UUID riderId, UUID orderId) {
        return jdbc.update("""
                update rider set status = 'OFFERED', current_order_id = ?, version = version + 1, updated_at = now()
                 where id = ? and status = 'AVAILABLE'
                """, orderId, riderId) == 1;
    }

    public boolean setRiderStatus(UUID riderId, Set<RiderStatus> from, RiderStatus to, UUID currentOrderId) {
        return jdbc.update(con -> {
            var ps = con.prepareStatement("""
                    update rider set status = ?, current_order_id = ?, version = version + 1, updated_at = now()
                     where id = ? and status = any(?)
                    """);
            ps.setString(1, to.name());
            ps.setObject(2, currentOrderId);
            ps.setObject(3, riderId);
            ps.setArray(4, con.createArrayOf("text", from.stream().map(Enum::name).toArray()));
            return ps;
        }) == 1;
    }

    public Optional<RiderStatus> riderStatus(UUID riderId) {
        return jdbc.query("select status from rider where id = ?", (rs, n) -> RiderStatus.valueOf(rs.getString(1)), riderId)
                .stream().findFirst();
    }

    public void logOffer(UUID assignmentId, UUID riderId, String outcome) {
        jdbc.update("insert into offer_log (assignment_id, rider_id, outcome) values (?, ?, ?)", assignmentId, riderId, outcome);
    }

    /** Riders already tried for this assignment (offered, declined, timed out): never offered it again. */
    public Set<UUID> triedRiders(UUID assignmentId) {
        return Set.copyOf(jdbc.queryForList("select distinct rider_id from offer_log where assignment_id = ?", UUID.class, assignmentId));
    }

    private static Assignment map(ResultSet rs, int row) throws SQLException {
        return new Assignment(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                rs.getObject("store_id", UUID.class), new GeoPoint(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng")),
                new GeoPoint(rs.getDouble("dropoff_lat"), rs.getDouble("dropoff_lng")),
                AssignmentStatus.valueOf(rs.getString("status")), rs.getObject("rider_id", UUID.class), rs.getInt("attempts"),
                instant(rs.getObject("offer_expires_at", OffsetDateTime.class)),
                instant(rs.getObject("search_deadline", OffsetDateTime.class)));
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }
}
