package com.quickcart.payment.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.quickcart.payment.domain.Payment;
import com.quickcart.payment.domain.PaymentStatus;
import com.quickcart.payment.domain.PspOperation;

@Repository
public class PaymentRepository {

    private static final String COLUMNS = """
            id, order_id, customer_id, store_id, amount_minor, items_subtotal_minor, delivery_fee_minor, currency,
            status, psp_reference, failure_reason, correlation_id""";

    private final JdbcTemplate jdbc;

    PaymentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(Payment p) {
        jdbc.update("""
                insert into payment (id, order_id, customer_id, store_id, amount_minor, items_subtotal_minor,
                                     delivery_fee_minor, currency, status, correlation_id)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, p.id(), p.orderId(), p.customerId(), p.storeId(), p.amountMinor(), p.itemsSubtotalMinor(),
                p.deliveryFeeMinor(), p.currency(), p.status().name(), p.correlationId());
    }

    public Optional<Payment> findByOrderId(UUID orderId) {
        return jdbc.query("select " + COLUMNS + " from payment where order_id = ?", PaymentRepository::map, orderId)
                .stream().findFirst();
    }

    public Optional<Payment> findById(UUID id) {
        return jdbc.query("select " + COLUMNS + " from payment where id = ?", PaymentRepository::map, id).stream().findFirst();
    }

    public Optional<Payment> findByPspReference(String reference) {
        return jdbc.query("select " + COLUMNS + " from payment where psp_reference = ?", PaymentRepository::map, reference)
                .stream().findFirst();
    }

    /**
     * Compare-and-set on status: moves the payment only if it is still in one of {@code from}. This
     * is what settles races (a void against an authorization webhook, a redelivered command).
     */
    public Optional<Payment> transition(UUID id, Collection<PaymentStatus> from, PaymentStatus to, String failureReason) {
        for (PaymentStatus status : from) {
            if (!status.canMoveTo(to)) {
                throw new IllegalStateException("Illegal transition " + status + " -> " + to);
            }
        }
        return jdbc.query("""
                update payment set status = ?, failure_reason = coalesce(?, failure_reason), version = version + 1,
                                   updated_at = now()
                 where id = ? and status = any(?)
                """ + " returning " + COLUMNS,
                ps -> {
                    ps.setString(1, to.name());
                    ps.setString(2, failureReason);
                    ps.setObject(3, id);
                    ps.setArray(4, ps.getConnection().createArrayOf("text", from.stream().map(Enum::name).toArray()));
                },
                PaymentRepository::map).stream().findFirst();
    }

    /** The reference is set once: from the 202 response or from the first webhook, whichever is first. */
    /**
     * Payments whose outcome we are waiting for: AUTH_UNKNOWN at once, the *_PENDING states once untouched since
     * {@code staleBefore}. Oldest first. No lock: every change the resolver makes is a compare-and-set.
     */
    public List<Payment> findUnresolved(java.time.Instant staleBefore, int limit) {
        return jdbc.query("select " + COLUMNS + """
                 from payment
                where status = 'AUTH_UNKNOWN'
                   or (status in ('AUTH_PENDING', 'CAPTURE_PENDING', 'VOID_PENDING') and updated_at < ?)
                order by updated_at
                limit ?
                """, PaymentRepository::map, java.sql.Timestamp.from(staleBefore), limit);
    }

    public void setPspReference(UUID id, String reference) {
        jdbc.update("update payment set psp_reference = coalesce(psp_reference, ?), updated_at = now() where id = ?", reference, id);
    }

    public void recordAttempt(UUID attemptId, UUID paymentId, PspOperation operation, String idempotencyKey, Integer httpStatus,
            String outcome, long latencyMs) {
        jdbc.update("""
                insert into payment_attempt (id, payment_id, operation, idempotency_key, http_status, outcome, latency_ms)
                values (?, ?, ?, ?, ?, ?, ?)
                """, attemptId, paymentId, operation.name(), idempotencyKey, httpStatus, outcome, (int) Math.min(latencyMs, Integer.MAX_VALUE));
    }

    /** Returns false if this PSP event was already received (the PSP delivers at least once). */
    public boolean recordWebhook(String pspEventId, String payload) {
        return jdbc.update("insert into psp_webhook_event (psp_event_id, payload) values (?, ?::jsonb) on conflict do nothing",
                pspEventId, payload) == 1;
    }

    private static Payment map(ResultSet rs, int row) throws SQLException {
        return new Payment(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class), rs.getString("customer_id"),
                rs.getObject("store_id", UUID.class), rs.getLong("amount_minor"), rs.getLong("items_subtotal_minor"),
                rs.getLong("delivery_fee_minor"), rs.getString("currency"), PaymentStatus.valueOf(rs.getString("status")),
                rs.getString("psp_reference"), rs.getString("failure_reason"), rs.getObject("correlation_id", UUID.class));
    }
}
