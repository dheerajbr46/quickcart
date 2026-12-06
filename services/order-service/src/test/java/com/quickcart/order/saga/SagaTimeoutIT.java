package com.quickcart.order.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.quickcart.contracts.AssignmentCancelled;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.LineItem;
import com.quickcart.contracts.OrderPickedUp;
import com.quickcart.contracts.PaymentAuthorized;
import com.quickcart.contracts.PaymentCaptured;
import com.quickcart.contracts.PaymentVoided;
import com.quickcart.contracts.ReservationConfirmed;
import com.quickcart.contracts.OrderDelivered;
import com.quickcart.contracts.ReservationExpired;
import com.quickcart.contracts.RiderAssigned;
import com.quickcart.contracts.StockCommitted;
import com.quickcart.contracts.StockReleased;
import com.quickcart.contracts.StockReserved;
import com.quickcart.messaging.Ids;
import com.quickcart.order.FakeInventory;
import com.quickcart.order.TestInfrastructure;
import com.quickcart.order.application.OrderSagaOrchestrator;
import com.quickcart.order.application.SagaOutbox;
import com.quickcart.order.application.SagaTimeoutScanner;
import com.quickcart.order.domain.Money;
import com.quickcart.order.domain.Order;
import com.quickcart.order.domain.PricedItem;
import com.quickcart.order.domain.SagaTimeouts;
import com.quickcart.order.persistence.OrderRepository;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Every row of the saga step table on timeout, every late-reply rule, and concurrent scanners. Nobody replies
 * unless the test does. Step timeouts are 1 s and the scheduled scanner runs every 100 ms, so tests that call
 * {@link SagaTimeoutScanner#scan()} themselves race with it on purpose.
 */
@SpringBootTest(properties = {
        "quickcart.order.saga.reserve-stock-timeout=1s",
        "quickcart.order.saga.authorize-payment-timeout=1s",
        "quickcart.order.saga.assign-rider-timeout=1s",
        "quickcart.order.saga.pickup-timeout=1s",
        "quickcart.order.saga.delivery-timeout=1s",
        "quickcart.order.saga.scan-interval=100ms"})
@Import(TestInfrastructure.class)
class SagaTimeoutIT {

    static final Duration WAIT = Duration.ofSeconds(15);
    static final UUID RIDER = UUID.fromString("01954a5e-1000-7000-8000-000000000001");

    @Autowired
    OrderSagaOrchestrator orchestrator;
    @Autowired
    SagaTimeoutScanner scanner;
    @Autowired
    OrderRepository orders;
    @Autowired
    SagaOutbox sagaOutbox;
    @Autowired
    TransactionTemplate transactions;
    @Autowired
    SagaTimeouts timeouts;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MeterRegistry meters;

    // --- step table: one test per row

    @Test
    void pending_noStockReply_isCancelled_andStockReleasedDefensively() {
        UUID order = createOrder();

        await().atMost(WAIT).until(() -> status(order).equals("CANCELLED"));

        assertThat(history(order)).containsExactly("->PENDING", "PENDING->CANCELLED:STOCK_TIMEOUT");
        assertThat(count(order, "ReleaseStock")).isOne();
        assertThat(deadline(order)).isNull();
    }

    @Test
    void stockReserved_noPaymentReply_compensatesPaymentAndStock_thenCancelledOnAcks() {
        UUID order = createOrder();
        reply(order, new StockReserved(order, UUID.randomUUID(), Instant.now().plusSeconds(300)));

        await().atMost(WAIT).until(() -> status(order).equals("CANCELLING"));
        assertThat(commandsAfter(order, "AuthorizePayment")).containsExactly("VoidPayment", "ReleaseStock");
        assertThat(pending(order)).containsExactlyInAnyOrder("VOID_PAYMENT", "RELEASE_STOCK");

        reply(order, new StockReleased(order, "PAYMENT_TIMEOUT"));
        assertThat(status(order)).isEqualTo("CANCELLING");
        reply(order, new PaymentVoided(order, null));

        assertThat(status(order)).isEqualTo("CANCELLED");
        assertThat(history(order)).endsWith("STOCK_RESERVED->CANCELLING:PAYMENT_TIMEOUT", "CANCELLING->CANCELLED:PAYMENT_TIMEOUT");
    }

    @Test
    void confirmed_noRider_compensatesAllThree_thenCancelledOnAcks() {
        UUID order = confirmedOrder();

        await().atMost(WAIT).until(() -> status(order).equals("CANCELLING"));
        // The assignment first, alone (ADR-0016); payment and stock only once dispatch confirms the cancel.
        assertThat(commandsAfter(order, "AssignRider")).containsExactly("CancelAssignment");
        reply(order, new AssignmentCancelled(order, null));
        assertThat(commandsAfter(order, "AssignRider")).containsExactly("CancelAssignment", "VoidPayment", "ReleaseStock");

        reply(order, new PaymentVoided(order, null));
        reply(order, new StockReleased(order, "RIDER_TIMEOUT"));

        assertThat(status(order)).isEqualTo("CANCELLED");
        assertThat(cancelReason(order)).isEqualTo("RIDER_TIMEOUT");
    }

    @Test
    void riderAssigned_pickupOverdue_onlyAlerts_once() {
        UUID order = confirmedOrder();
        reply(order, new RiderAssigned(order, RIDER, 600));
        double before = timeoutsCounted("AWAIT_PICKUP");

        await().atMost(WAIT).until(() -> deadline(order) == null);
        long version = version(order);
        scanner.scan();
        scanner.scan();

        assertThat(status(order)).isEqualTo("RIDER_ASSIGNED");
        assertThat(version(order)).as("alerted once, never touched again").isEqualTo(version);
        assertThat(timeoutsCounted("AWAIT_PICKUP") - before).isGreaterThanOrEqualTo(1);   // global counter
        assertThat(commandsAfter(order, "AssignRider")).isEmpty();
        // the rider can still complete it
        reply(order, new OrderPickedUp(order, RIDER, Instant.now()));
        assertThat(status(order)).isEqualTo("PICKED_UP");
    }

    @Test
    void pickedUp_deliveryOverdue_onlyAlerts() {
        UUID order = confirmedOrder();
        reply(order, new RiderAssigned(order, RIDER, 600));
        reply(order, new OrderPickedUp(order, RIDER, Instant.now()));
        double before = timeoutsCounted("AWAIT_DELIVERY");

        await().atMost(WAIT).until(() -> deadline(order) == null);
        long version = version(order);
        scanner.scan();

        assertThat(status(order)).isEqualTo("PICKED_UP");
        assertThat(version(order)).isEqualTo(version);
        assertThat(timeoutsCounted("AWAIT_DELIVERY") - before).isGreaterThanOrEqualTo(1);   // global counter
    }

    @Test
    void aSagaThatIsNotDueIsLeftAlone() {
        UUID order = createOrder(Duration.ofMinutes(10));

        scanner.scan();

        assertThat(status(order)).isEqualTo("PENDING");
        assertThat(history(order)).containsExactly("->PENDING");
    }

    // --- concurrency

    /** Two explicit scanners plus the scheduled one race over the same due sagas: each is timed out exactly once. */
    @Test
    void concurrentScanners_timeOutEachSagaExactlyOnce() throws Exception {
        double errorsBefore = meters.counter("quickcart.saga.timeout_errors").count();
        List<UUID> batch = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            batch.add(createOrder(Duration.ofMillis(400)));
        }
        Thread.sleep(500);   // all due at once
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> scans = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                scans.add(pool.submit(() -> {
                    start.await();
                    return scanner.scan();
                }));
            }
            for (Future<Integer> scan : scans) {
                scan.get(1, TimeUnit.MINUTES);
            }
        } finally {
            pool.shutdownNow();
        }
        await().atMost(WAIT).until(() -> batch.stream().allMatch(o -> status(o).equals("CANCELLED")));

        for (UUID order : batch) {
            assertThat(history(order)).as("order %s", order).containsExactly("->PENDING", "PENDING->CANCELLED:STOCK_TIMEOUT");
            assertThat(count(order, "ReleaseStock")).as("order %s", order).isOne();
        }
        assertThat(meters.counter("quickcart.saga.timeout_errors").count()).isEqualTo(errorsBefore);
    }

    // --- late replies (saga rule 3), each after a real timeout

    @Test
    void lateStockReserved_afterTheStockTimeout_isReleased() {
        UUID order = createOrder();
        await().atMost(WAIT).until(() -> status(order).equals("CANCELLED"));

        reply(order, new StockReserved(order, UUID.randomUUID(), Instant.now().plusSeconds(300)));

        assertThat(status(order)).isEqualTo("CANCELLED");
        assertThat(count(order, "ReleaseStock")).isEqualTo(2);
        assertThat(count(order, "AuthorizePayment")).isZero();
    }

    @Test
    void latePaymentAuthorized_whileCancelling_andAfterCancelled_isVoidedEachTime() {
        UUID order = createOrder();
        reply(order, new StockReserved(order, UUID.randomUUID(), Instant.now().plusSeconds(300)));
        await().atMost(WAIT).until(() -> status(order).equals("CANCELLING"));

        reply(order, new PaymentAuthorized(order, UUID.randomUUID(), 12400, "INR"));
        assertThat(status(order)).isEqualTo("CANCELLING");
        assertThat(count(order, "VoidPayment")).isEqualTo(2);
        assertThat(count(order, "AssignRider")).isZero();

        reply(order, new StockReleased(order, "PAYMENT_TIMEOUT"));
        reply(order, new PaymentVoided(order, null));
        assertThat(status(order)).isEqualTo("CANCELLED");
        reply(order, new PaymentAuthorized(order, UUID.randomUUID(), 12400, "INR"));

        assertThat(count(order, "VoidPayment")).isEqualTo(3);
        assertThat(status(order)).isEqualTo("CANCELLED");
    }

    @Test
    void lateRiderAssigned_whileCancelling_andAfterCancelled_isCancelledEachTime() {
        UUID order = confirmedOrder();
        await().atMost(WAIT).until(() -> status(order).equals("CANCELLING"));

        reply(order, new RiderAssigned(order, RIDER, 600));
        assertThat(count(order, "CancelAssignment")).isEqualTo(2);
        assertThat(status(order)).isEqualTo("CANCELLING");
        assertThat(rider(order)).isNull();

        reply(order, new AssignmentCancelled(order, null));
        reply(order, new PaymentVoided(order, null));
        reply(order, new StockReleased(order, "RIDER_TIMEOUT"));
        reply(order, new RiderAssigned(order, RIDER, 600));

        assertThat(status(order)).isEqualTo("CANCELLED");
        assertThat(count(order, "CancelAssignment")).isEqualTo(3);
    }

    @Test
    void reservationExpired_whileConfirmed_cancels_withoutReleasingStockItNoLongerHolds() {
        UUID order = confirmedOrder(Duration.ofMinutes(10));

        reply(order, new ReservationExpired(order));

        assertThat(status(order)).isEqualTo("CANCELLING");
        assertThat(commandsAfter(order, "AssignRider")).containsExactly("CancelAssignment");
        reply(order, new AssignmentCancelled(order, null));
        assertThat(commandsAfter(order, "AssignRider")).containsExactly("CancelAssignment", "VoidPayment");
        reply(order, new PaymentVoided(order, null));
        assertThat(status(order)).isEqualTo("CANCELLED");
        assertThat(cancelReason(order)).isEqualTo("RESERVATION_EXPIRED");
    }

    @Test
    void reservationExpired_afterTheRiderIsAssigned_alsoCancels() {
        UUID order = confirmedOrder(Duration.ofMinutes(10));
        reply(order, new RiderAssigned(order, RIDER, 600));

        reply(order, new ReservationExpired(order));

        assertThat(status(order)).isEqualTo("CANCELLING");
        assertThat(commandsAfter(order, "AssignRider")).containsExactly("CancelAssignment");
    }

    /**
     * B39 end to end: the rider timeout fires while the rider's pickup is still in flight. Dispatch refuses the
     * cancel and re-announces the pickup; the order goes forward and the payment is captured, never voided.
     */
    @Test
    void riderTimeout_racingAPickup_goesForward_capturesNotVoids() {
        UUID order = confirmedOrder();
        await().atMost(WAIT).until(() -> status(order).equals("CANCELLING"));

        reply(order, new OrderPickedUp(order, RIDER, Instant.now()));   // what dispatch re-announces on the cancel

        assertThat(status(order)).isEqualTo("PICKED_UP");
        assertThat(cancelReason(order)).isNull();
        assertThat(commandsAfter(order, "AssignRider")).containsExactly("CancelAssignment", "CommitStock", "CapturePayment");
        reply(order, new OrderDelivered(order, RIDER, Instant.now()));
        assertThat(status(order)).isEqualTo("DELIVERED");
    }

    @Test
    void reservationExpired_whileStockReserved_isStale() {
        UUID order = createOrder(Duration.ofMinutes(10));
        reply(order, new StockReserved(order, UUID.randomUUID(), Instant.now().plusSeconds(300)));

        reply(order, new ReservationExpired(order));

        assertThat(status(order)).isEqualTo("STOCK_RESERVED");
        assertThat(commandsAfter(order, "AuthorizePayment")).isEmpty();
    }

    @Test
    void acks_changeNothing_andSendNothing() {
        UUID order = confirmedOrder(Duration.ofMinutes(10));
        reply(order, new RiderAssigned(order, RIDER, 600));
        reply(order, new OrderPickedUp(order, RIDER, Instant.now()));
        int commands = commands(order).size();

        reply(order, new ReservationConfirmed(order));
        reply(order, new StockCommitted(order));
        reply(order, new PaymentCaptured(order, UUID.randomUUID(), 12400, "INR"));

        assertThat(status(order)).isEqualTo("PICKED_UP");
        assertThat(commands(order)).hasSize(commands);
    }

    // --- helpers

    private UUID createOrder() {
        return createOrder(timeouts.reserveStock());
    }

    /** A PENDING order whose stock deadline is {@code timeout} from now (via its own SagaTimeouts). */
    private UUID createOrder(Duration timeout) {
        UUID orderId = Ids.newId();
        Instant now = Instant.now();
        SagaTimeouts custom = new SagaTimeouts(timeout, timeout, timeout, timeout, timeout, timeouts.holdSeconds());
        Order.Placed placed = Order.place(orderId, "cust-timeouts", FakeInventory.STORE, new GeoPoint(17.44, 78.35),
                new GeoPoint(17.445, 78.35), List.of(new LineItem("FLASH-001", 1)), new Money(9900, "INR"),
                new Money(2500, "INR"), "tok_visa", custom, now);
        transactions.executeWithoutResult(status -> {
            orders.insert(placed.order(), List.of(new PricedItem("FLASH-001", 1, 9900)), UUID.randomUUID().toString(), "0".repeat(64));
            sagaOutbox.write(placed.order(), placed.transition(), null, now);
        });
        return orderId;
    }

    private UUID confirmedOrder() {
        UUID order = createOrder(Duration.ofMinutes(10));
        reply(order, new StockReserved(order, UUID.randomUUID(), Instant.now().plusSeconds(300)));
        reply(order, new PaymentAuthorized(order, UUID.randomUUID(), 12400, "INR"));   // next deadline: 1 s
        return order;
    }

    /** CONFIRMED with the rider deadline set from the configured timeouts, then pushed out to {@code deadline}. */
    private UUID confirmedOrder(Duration deadline) {
        UUID order = confirmedOrder();
        jdbc.update("update saga_instance set step_deadline = now() + ? * interval '1 millisecond' where order_id = ?",
                deadline.toMillis(), order);
        return order;
    }

    private void reply(UUID orderId, Record payload) {
        orchestrator.onReply(envelopes.wrap(payload, orderId.toString(), orderId, null));
    }

    private String status(UUID orderId) {
        return jdbc.queryForObject("select status from orders where id = ?", String.class, orderId);
    }

    private String cancelReason(UUID orderId) {
        return jdbc.queryForObject("select cancel_reason from orders where id = ?", String.class, orderId);
    }

    private UUID rider(UUID orderId) {
        return jdbc.queryForObject("select rider_id from orders where id = ?", UUID.class, orderId);
    }

    private Instant deadline(UUID orderId) {
        var value = jdbc.queryForObject("select step_deadline from saga_instance where order_id = ?",
                java.time.OffsetDateTime.class, orderId);
        return value == null ? null : value.toInstant();
    }

    private List<String> pending(UUID orderId) {
        return jdbc.queryForList("select unnest(pending_compensations) from saga_instance where order_id = ?", String.class, orderId);
    }

    private List<String> history(UUID orderId) {
        return jdbc.queryForList("""
                select coalesce(from_status, '') || '->' || to_status || case when from_status is null then '' else ':' || reason end
                  from order_status_history where order_id = ? order by id""", String.class, orderId);
    }

    /** Commands (not status events) this order wrote to the outbox, in order. */
    private List<String> commands(UUID orderId) {
        return jdbc.queryForList("select event_type from outbox where message_key = ? and event_type <> 'OrderStatusChanged' order by seq",
                String.class, orderId.toString());
    }

    private List<String> commandsAfter(UUID orderId, String eventType) {
        List<String> all = commands(orderId);
        int last = all.lastIndexOf(eventType);
        assertThat(last).as("%s in %s", eventType, all).isNotNegative();
        return all.subList(last + 1, all.size());
    }

    private int count(UUID orderId, String eventType) {
        return jdbc.queryForObject("select count(*) from outbox where message_key = ? and event_type = ?", Integer.class,
                orderId.toString(), eventType);
    }

    private long version(UUID orderId) {
        return jdbc.queryForObject("select version from orders where id = ?", Long.class, orderId);
    }

    private double timeoutsCounted(String step) {
        return meters.counter("quickcart.saga.timeouts", "step", step).count();
    }
}
