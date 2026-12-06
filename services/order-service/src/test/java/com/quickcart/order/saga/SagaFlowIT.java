package com.quickcart.order.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.LineItem;
import com.quickcart.contracts.PaymentAuthorized;
import com.quickcart.contracts.StockReserved;
import com.quickcart.contracts.Topics;
import com.quickcart.messaging.Ids;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.order.FakeInventory;
import com.quickcart.order.TestInfrastructure;
import com.quickcart.order.application.OrderSagaOrchestrator;
import com.quickcart.order.application.PlaceOrderService;
import com.quickcart.order.application.SagaOutbox;
import com.quickcart.order.domain.Money;
import com.quickcart.order.domain.Order;
import com.quickcart.order.domain.PricedItem;
import com.quickcart.order.domain.SagaTimeouts;
import com.quickcart.order.persistence.OrderRepository;

import io.micrometer.core.instrument.MeterRegistry;

/** The saga over real Kafka and Postgres, with auto-replying fake participants. */
@SpringBootTest
@Import({TestInfrastructure.class, AutoReplyingParticipants.class})
class SagaFlowIT {

    @DynamicPropertySource
    static void inventory(DynamicPropertyRegistry registry) {
        registry.add("quickcart.order.inventory.base-url", FakeInventory.INSTANCE::baseUrl);
    }

    @Autowired
    PlaceOrderService placeOrder;
    @Autowired
    OrderSagaOrchestrator orchestrator;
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
    KafkaTemplate<String, String> kafka;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MeterRegistry meters;

    @BeforeEach
    void setUp() {
        FakeInventory.INSTANCE.reset();
    }

    @Test
    void happyPath_reachesDelivered_withEveryTransitionRecordedAndPublished() {
        long confirmedBefore = timerCount("quickcart.saga.time_to_confirmed");
        long deliveredBefore = timerCount("quickcart.saga.duration", "outcome", "DELIVERED");
        UUID orderId = place("tok_visa");

        await().atMost(Duration.ofSeconds(60)).until(() -> status(orderId).equals("DELIVERED"));

        assertThat(history(orderId)).containsExactly("->PENDING", "PENDING->STOCK_RESERVED", "STOCK_RESERVED->CONFIRMED",
                "CONFIRMED->RIDER_ASSIGNED", "RIDER_ASSIGNED->PICKED_UP", "PICKED_UP->DELIVERED");
        assertThat(eventTypes(orderId)).containsExactly(
                "ReserveStock", "OrderStatusChanged",
                "AuthorizePayment", "OrderStatusChanged",
                "ConfirmReservation", "AssignRider", "OrderStatusChanged",
                "OrderStatusChanged",
                "CommitStock", "CapturePayment", "OrderStatusChanged",
                "OrderStatusChanged");
        assertThat(jdbc.queryForObject("select rider_id from orders where id = ?", UUID.class, orderId))
                .isEqualTo(AutoReplyingParticipants.RIDER);
        assertThat(jdbc.queryForObject("select current_step || ':' || (step_deadline is null) from saga_instance where order_id = ?",
                String.class, orderId)).isEqualTo("DONE:true");
        // Every reply bumps the version, so 8 means all were applied, including the three acks
        // (ReservationConfirmed, StockCommitted, PaymentCaptured), which changed nothing else.
        await().atMost(Duration.ofSeconds(30)).until(() -> version(orderId) == 8);
        assertThat(status(orderId)).isEqualTo("DELIVERED");
        assertThat(eventTypes(orderId)).hasSize(12);
        // The dashboard's latency panels: placed → CONFIRMED (load-test SLO) and placed → terminal.
        assertThat(timerCount("quickcart.saga.time_to_confirmed")).isEqualTo(confirmedBefore + 1);
        assertThat(timerCount("quickcart.saga.duration", "outcome", "DELIVERED")).isEqualTo(deliveredBefore + 1);
    }

    @Test
    void paymentDeclined_compensatesAndEndsCancelled() {
        long confirmedBefore = timerCount("quickcart.saga.time_to_confirmed");
        UUID orderId = place("tok_decline");

        await().atMost(Duration.ofSeconds(60)).until(() -> status(orderId).equals("CANCELLED"));

        assertThat(history(orderId)).containsExactly("->PENDING", "PENDING->STOCK_RESERVED", "STOCK_RESERVED->CANCELLING",
                "CANCELLING->CANCELLED");
        assertThat(eventTypes(orderId)).contains("VoidPayment", "ReleaseStock").doesNotContain("AssignRider", "CapturePayment");
        assertThat(jdbc.queryForObject("select cancel_reason from orders where id = ?", String.class, orderId))
                .isEqualTo("PAYMENT_DECLINED");
        assertThat(jdbc.queryForObject("select cardinality(pending_compensations) from saga_instance where order_id = ?",
                Integer.class, orderId)).isZero();
        assertThat(timerCount("quickcart.saga.time_to_confirmed")).isEqualTo(confirmedBefore);   // never confirmed
    }

    @Test
    void duplicateReply_sameEventId_isIgnored_andNoCommandIsSentTwice() {
        UUID orderId = createIgnoredOrder();
        EventEnvelope reply = envelopes.wrap(new StockReserved(orderId, UUID.randomUUID(), Instant.now().plusSeconds(300)),
                orderId.toString(), orderId, null);
        double duplicatesBefore = duplicates();

        send(Topics.INVENTORY_EVENTS, reply);
        send(Topics.INVENTORY_EVENTS, reply);

        await().atMost(Duration.ofSeconds(30)).until(() -> duplicates() - duplicatesBefore >= 1);
        assertThat(status(orderId)).isEqualTo("STOCK_RESERVED");
        assertThat(count(orderId, "AuthorizePayment")).isOne();
        assertThat(history(orderId)).containsExactly("->PENDING", "PENDING->STOCK_RESERVED");
    }

    @Test
    void reEmittedReply_newEventId_isStale_andChangesNothing() {
        UUID orderId = createIgnoredOrder();
        StockReserved reserved = new StockReserved(orderId, UUID.randomUUID(), Instant.now().plusSeconds(300));

        orchestrator.onReply(envelopes.wrap(reserved, orderId.toString(), orderId, null));
        orchestrator.onReply(envelopes.wrap(reserved, orderId.toString(), orderId, null));

        assertThat(status(orderId)).isEqualTo("STOCK_RESERVED");
        assertThat(count(orderId, "AuthorizePayment")).isOne();
        assertThat(meters.counter("quickcart.saga.stale_reply", "type", "StockReserved", "status", "STOCK_RESERVED").count())
                .isGreaterThanOrEqualTo(1);
    }

    @Test
    void lateAuthorizationAfterCancellation_isVoided() {
        UUID orderId = createIgnoredOrder();
        jdbc.update("update orders set status = 'CANCELLED' where id = ?", orderId);

        orchestrator.onReply(envelopes.wrap(new PaymentAuthorized(orderId, UUID.randomUUID(), 12400, "INR"),
                orderId.toString(), orderId, null));

        assertThat(count(orderId, "VoidPayment")).isOne();
        assertThat(status(orderId)).isEqualTo("CANCELLED");
    }

    /**
     * The three compensation acks of one order arrive at once on three topics. Without the version
     * check each transaction would remove its own item from the same stale {A, B, C} and the order
     * would never reach CANCELLED (lost update). With it, losers retry on fresh state.
     */
    @Test
    void concurrentCompensationAcks_neverLoseAnUpdate_andTheOrderEndsCancelled() throws Exception {
        int conflicts = 0;
        for (int round = 0; round < 5; round++) {
            UUID orderId = createIgnoredOrder();
            reply(orderId, new StockReserved(orderId, UUID.randomUUID(), Instant.now().plusSeconds(300)));
            reply(orderId, new PaymentAuthorized(orderId, UUID.randomUUID(), 12400, "INR"));
            reply(orderId, new com.quickcart.contracts.RiderAssignmentFailed(orderId, "NO_RIDERS_AVAILABLE"));
            assertThat(status(orderId)).isEqualTo("CANCELLING");

            List<Record> acks = List.of(new com.quickcart.contracts.StockReleased(orderId, "NO_RIDER"),
                    new com.quickcart.contracts.PaymentVoided(orderId, null),
                    new com.quickcart.contracts.AssignmentCancelled(orderId, null));
            java.util.concurrent.atomic.AtomicInteger retried = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(acks.size());
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(acks.size());
            try {
                List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
                for (Record ack : acks) {
                    EventEnvelope envelope = envelopes.wrap(ack, orderId.toString(), orderId, null);
                    futures.add(pool.submit(() -> {
                        barrier.await();
                        while (true) {   // the listener container's retry, played by the test
                            try {
                                orchestrator.onReply(envelope);
                                return null;
                            } catch (org.springframework.dao.OptimisticLockingFailureException e) {
                                retried.incrementAndGet();
                            }
                        }
                    }));
                }
                for (var future : futures) {
                    future.get(1, java.util.concurrent.TimeUnit.MINUTES);
                }
            } finally {
                pool.shutdownNow();
            }
            conflicts += retried.get();
            assertThat(status(orderId)).as("round %d", round).isEqualTo("CANCELLED");
        }
        System.out.println("version conflicts retried: " + conflicts);
    }

    @Test
    void replyForAnUnknownOrder_isConsumedWithoutError() {
        UUID unknown = UUID.randomUUID();

        orchestrator.onReply(envelopes.wrap(new StockReserved(unknown, UUID.randomUUID(), Instant.now()), unknown.toString(), unknown, null));

        assertThat(meters.counter("quickcart.saga.unknown_order", "type", "StockReserved").count()).isGreaterThanOrEqualTo(1);
    }

    // --- helpers

    private UUID place(String token) {
        return placeOrder.place("cust-" + UUID.randomUUID(), UUID.randomUUID().toString(), new GeoPoint(17.445, 78.35),
                List.of(new LineItem("FLASH-001", 1)), token).orderId();
    }

    /** A PENDING order (with ReserveStock in the outbox) that the fake participants leave alone. */
    private UUID createIgnoredOrder() {
        UUID orderId = Ids.newId();
        AutoReplyingParticipants.IGNORED.add(orderId);
        Instant now = Instant.now();
        Order.Placed placed = Order.place(orderId, "cust-manual", FakeInventory.STORE, new GeoPoint(17.44, 78.35),
                new GeoPoint(17.445, 78.35), List.of(new LineItem("FLASH-001", 1)), new Money(9900, "INR"),
                new Money(2500, "INR"), "tok_visa", timeouts, now);
        transactions.executeWithoutResult(status -> {
            orders.insert(placed.order(), List.of(new PricedItem("FLASH-001", 1, 9900)), UUID.randomUUID().toString(), "0".repeat(64));
            sagaOutbox.write(placed.order(), placed.transition(), null, now);
        });
        return orderId;
    }

    private void reply(UUID orderId, Record payload) {
        orchestrator.onReply(envelopes.wrap(payload, orderId.toString(), orderId, null));
    }

    private void send(String topic, EventEnvelope envelope) {
        kafka.send(topic, envelope.aggregateId(), MessagingJson.MAPPER.writeValueAsString(envelope)).join();
    }

    private String status(UUID orderId) {
        return jdbc.queryForObject("select status from orders where id = ?", String.class, orderId);
    }

    private List<String> history(UUID orderId) {
        return jdbc.queryForList("select coalesce(from_status, '') || '->' || to_status from order_status_history where order_id = ? order by id",
                String.class, orderId);
    }

    private List<String> eventTypes(UUID orderId) {
        return jdbc.queryForList("select event_type from outbox where message_key = ? order by seq", String.class, orderId.toString());
    }

    private int count(UUID orderId, String eventType) {
        return jdbc.queryForObject("select count(*) from outbox where message_key = ? and event_type = ?", Integer.class,
                orderId.toString(), eventType);
    }

    private long version(UUID orderId) {
        return jdbc.queryForObject("select version from orders where id = ?", Long.class, orderId);
    }

    private double duplicates() {
        return meters.counter("quickcart.saga.duplicate_reply", "type", "StockReserved").count();
    }

    private long timerCount(String name, String... tags) {
        var timer = meters.find(name).tags(tags).timer();
        return timer == null ? 0 : timer.count();
    }
}
