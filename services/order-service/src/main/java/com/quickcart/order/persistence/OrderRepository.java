package com.quickcart.order.persistence;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.order.domain.Compensation;
import com.quickcart.order.domain.Money;
import com.quickcart.order.domain.Order;
import com.quickcart.order.domain.OrderStatus;
import com.quickcart.order.domain.PricedItem;
import com.quickcart.order.domain.SagaInstance;
import com.quickcart.order.domain.SagaStep;
import com.quickcart.order.domain.SagaTimeouts;

import tools.jackson.core.type.TypeReference;

/** Explicit SQL; the order row's version is the optimistic lock for the whole aggregate (order + saga). */
@Repository
public class OrderRepository {

    private static final TypeReference<List<PricedItem>> ITEMS = new TypeReference<>() {
    };

    private final JdbcTemplate jdbc;
    private final SagaTimeouts timeouts;

    OrderRepository(JdbcTemplate jdbc, SagaTimeouts timeouts) {
        this.jdbc = jdbc;
        this.timeouts = timeouts;
    }

    /**
     * Inserts the order and its saga, or returns false when this customer already used the
     * idempotency key. ON CONFLICT DO NOTHING waits for a concurrent insert of the same key to
     * commit, so exactly one of two racing requests creates the order.
     */
    public boolean insert(Order order, List<PricedItem> items, String idempotencyKey, String requestHash) {
        int inserted = jdbc.update("""
                insert into orders (id, customer_id, store_id, status, items, items_subtotal_minor, delivery_fee_minor,
                                    total_minor, currency, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng,
                                    payment_method_token, idempotency_key, request_hash, version)
                values (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                on conflict (customer_id, idempotency_key) do nothing
                """, order.id(), order.customerId(), order.storeId(), order.status().name(),
                MessagingJson.MAPPER.writeValueAsString(items), order.itemsSubtotal().amountMinor(),
                order.deliveryFee().amountMinor(), order.total().amountMinor(), order.total().currency(),
                order.pickup().lat(), order.pickup().lng(), order.dropoff().lat(), order.dropoff().lng(),
                order.paymentMethodToken(), idempotencyKey, requestHash);
        if (inserted == 0) {
            return false;
        }
        SagaInstance saga = order.saga();
        jdbc.update(con -> {
            var ps = con.prepareStatement("""
                    insert into saga_instance (order_id, current_step, step_deadline, pending_compensations, version)
                    values (?, ?, ?, ?, 0)
                    """);
            ps.setObject(1, order.id());
            ps.setString(2, saga.step().name());
            ps.setTimestamp(3, timestamp(saga.stepDeadline()));
            ps.setArray(4, compensations(con, saga.pendingCompensations()));
            return ps;
        });
        return true;
    }

    public Optional<IdempotencyRecord> findByIdempotencyKey(String customerId, String idempotencyKey) {
        return jdbc.query("select id, request_hash, status from orders where customer_id = ? and idempotency_key = ?",
                (rs, n) -> new IdempotencyRecord(rs.getObject("id", UUID.class), rs.getString("request_hash"),
                        OrderStatus.valueOf(rs.getString("status"))),
                customerId, idempotencyKey).stream().findFirst();
    }

    public Optional<VersionedOrder> load(UUID orderId) {
        return jdbc.query("""
                select o.*, s.current_step, s.step_deadline, s.pending_compensations
                  from orders o join saga_instance s on s.order_id = o.id
                 where o.id = ?
                """, (rs, n) -> new VersionedOrder(restore(rs), rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()), orderId).stream().findFirst();
    }

    /** Sagas past their step deadline, oldest first. Not locked: {@link #lockIfDue} locks and re-checks each one. */
    public List<UUID> dueSagas(Instant now, int limit) {
        return jdbc.queryForList("select order_id from saga_instance where step_deadline <= ? order by step_deadline limit ?",
                UUID.class, timestamp(now), limit);
    }

    /**
     * Locks the order if its deadline is still due; false if it is not due any more (handled by someone else) or
     * another transaction holds it (SKIP LOCKED: a reply or another scanner is working on it, the next scan will
     * see the result). Locks the {@code orders} row, the same row reply handling locks first, so a scanner and a
     * reply can never deadlock.
     */
    public boolean lockIfDue(UUID orderId, Instant now) {
        return !jdbc.queryForList("""
                select o.id from orders o join saga_instance s on s.order_id = o.id
                 where o.id = ? and s.step_deadline <= ?
                   for update of o skip locked
                """, UUID.class, orderId, timestamp(now)).isEmpty();
    }

    /** Saves a changed order; fails if someone else saved it since it was loaded. */
    public void update(Order order, long expectedVersion) {
        int updated = jdbc.update("""
                update orders set status = ?, rider_id = ?, cancel_reason = ?, version = version + 1, updated_at = now()
                 where id = ? and version = ?
                """, order.status().name(), order.riderId(), order.cancelReason(), order.id(), expectedVersion);
        if (updated == 0) {
            throw new OptimisticLockingFailureException("Order " + order.id() + " changed since version " + expectedVersion);
        }
        SagaInstance saga = order.saga();
        jdbc.update(con -> {
            var ps = con.prepareStatement("""
                    update saga_instance
                       set current_step = ?, step_deadline = ?, pending_compensations = ?, version = version + 1,
                           updated_at = now()
                     where order_id = ?
                    """);
            ps.setString(1, saga.step().name());
            ps.setTimestamp(2, timestamp(saga.stepDeadline()));
            ps.setArray(3, compensations(con, saga.pendingCompensations()));
            ps.setObject(4, order.id());
            return ps;
        });
    }

    public void appendHistory(UUID orderId, OrderStatus from, OrderStatus to, String reason, Instant at) {
        jdbc.update("insert into order_status_history (order_id, from_status, to_status, reason, at) values (?, ?, ?, ?, ?)",
                orderId, from == null ? null : from.name(), to.name(), reason, timestamp(at));
    }

    public Optional<OrderView> view(UUID orderId) {
        return jdbc.query("select * from orders where id = ?", (rs, n) -> new OrderView(
                rs.getObject("id", UUID.class), rs.getString("customer_id"), rs.getObject("store_id", UUID.class),
                rs.getString("status"), MessagingJson.MAPPER.readValue(rs.getString("items"), ITEMS),
                rs.getLong("items_subtotal_minor"), rs.getLong("delivery_fee_minor"), rs.getLong("total_minor"),
                rs.getString("currency"), new GeoPoint(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng")),
                new GeoPoint(rs.getDouble("dropoff_lat"), rs.getDouble("dropoff_lng")),
                rs.getObject("rider_id", UUID.class), rs.getString("cancel_reason"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant(), history(orderId)), orderId)
                .stream().findFirst();
    }

    /** Newest first; served by index orders_customer_created when filtered by customer. */
    public List<OrderSummary> summaries(String customerId, int offset, int limit) {
        String where = customerId == null ? "" : "where customer_id = ? ";
        Object[] args = customerId == null ? new Object[] { limit, offset } : new Object[] { customerId, limit, offset };
        return jdbc.query("select id, customer_id, status, total_minor, currency, created_at, updated_at from orders "
                + where + "order by created_at desc, id limit ? offset ?", (rs, n) -> new OrderSummary(
                        rs.getObject("id", UUID.class), rs.getString("customer_id"), rs.getString("status"),
                        rs.getLong("total_minor"), rs.getString("currency"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("updated_at", OffsetDateTime.class).toInstant()), args);
    }

    private List<HistoryEntry> history(UUID orderId) {
        return jdbc.query("select from_status, to_status, reason, at from order_status_history where order_id = ? order by id",
                (rs, n) -> new HistoryEntry(rs.getString("from_status"), rs.getString("to_status"), rs.getString("reason"),
                        rs.getObject("at", OffsetDateTime.class).toInstant()), orderId);
    }

    private Order restore(ResultSet rs) throws SQLException {
        List<PricedItem> items = MessagingJson.MAPPER.readValue(rs.getString("items"), ITEMS);
        String currency = rs.getString("currency");
        OffsetDateTime deadline = rs.getObject("step_deadline", OffsetDateTime.class);
        Set<Compensation> pending = EnumSet.noneOf(Compensation.class);
        for (String name : (String[]) rs.getArray("pending_compensations").getArray()) {
            pending.add(Compensation.valueOf(name));
        }
        return Order.restore(rs.getObject("id", UUID.class), rs.getString("customer_id"), rs.getObject("store_id", UUID.class),
                new GeoPoint(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng")),
                new GeoPoint(rs.getDouble("dropoff_lat"), rs.getDouble("dropoff_lng")),
                items.stream().map(PricedItem::toLineItem).toList(),
                new Money(rs.getLong("items_subtotal_minor"), currency), new Money(rs.getLong("delivery_fee_minor"), currency),
                rs.getString("payment_method_token"), timeouts, OrderStatus.valueOf(rs.getString("status")),
                new SagaInstance(SagaStep.valueOf(rs.getString("current_step")), deadline == null ? null : deadline.toInstant(),
                        pending),
                rs.getObject("rider_id", UUID.class), rs.getString("cancel_reason"));
    }

    private static Array compensations(java.sql.Connection con, Set<Compensation> pending) throws SQLException {
        return con.createArrayOf("text", pending.stream().sorted().map(Enum::name).toArray());
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    public record IdempotencyRecord(UUID orderId, String requestHash, OrderStatus status) {
    }

    public record VersionedOrder(Order order, long version, Instant createdAt) {
    }

    public record OrderSummary(UUID id, String customerId, String status, long totalMinor, String currency,
            Instant createdAt, Instant updatedAt) {
    }

    public record HistoryEntry(String fromStatus, String toStatus, String reason, Instant at) {
    }

    public record OrderView(UUID id, String customerId, UUID storeId, String status, List<PricedItem> items,
            long itemsSubtotalMinor, long deliveryFeeMinor, long totalMinor, String currency, GeoPoint pickup, GeoPoint dropoff,
            UUID riderId, String cancelReason, Instant createdAt, Instant updatedAt, List<HistoryEntry> history) {
    }
}
