package com.quickcart.tracking;

import static com.quickcart.tracking.TrackingTestSupport.publish;
import static com.quickcart.tracking.TrackingTestSupport.t;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.OrderDelivered;
import com.quickcart.contracts.OrderStatusChanged;
import com.quickcart.contracts.RiderAssigned;
import com.quickcart.contracts.RiderLocationUpdated;
import com.quickcart.contracts.Topics;
import com.quickcart.tracking.SseClient.Event;
import com.quickcart.tracking.store.TrackStore;
import com.quickcart.web.test.TestTokens;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "quickcart.tracking.heartbeat-interval=300ms",
        "quickcart.tracking.location-push-interval=1s" })
@Import(TrackingTestSupport.class)
class TrackingIT {

    static final String CUSTOMER = "01954a5e-2000-7000-8000-000000000001";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TrackingTestSupport.properties(registry);
    }

    @Value("${local.server.port}")
    int port;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    TrackStore store;
    @Autowired
    TrackingTestSupport.RecordingNotifications notifications;

    void status(UUID order, String from, String to, Instant at) {
        publish(kafka, envelopes, Topics.ORDER_EVENTS, order.toString(),
                new OrderStatusChanged(order, CUSTOMER, from, to, to, at));
    }

    void ping(UUID rider, double lat, double lng) {
        publish(kafka, envelopes, Topics.RIDER_LOCATIONS, rider.toString(),
                new RiderLocationUpdated(rider, lat, lng, Instant.now(), null));
    }

    UUID placed() {
        UUID order = UUID.randomUUID();
        status(order, null, "PENDING", t(0));
        await().atMost(Duration.ofSeconds(30)).until(() -> store.find(order).map(v -> "PENDING".equals(v.status())).orElse(false));
        return order;
    }

    @Test
    void theStreamEndsWhenTheTokenExpires_soTheClientReconnectsWithAFreshOne() throws Exception {
        UUID order = placed();
        long opened = System.nanoTime();
        try (SseClient sse = SseClient.open(port, "/orders/" + order + "/track",
                TestTokens.customerExpiringIn(CUSTOMER, Duration.ofSeconds(3)))) {
            assertThat(sse.status).isEqualTo(200);
            assertThat(sse.next().name()).isEqualTo("snapshot");

            assertThat(sse.next()).isEqualTo(SseClient.END);   // closed by the server, the order is not finished
        }
        assertThat(Duration.ofNanos(System.nanoTime() - opened)).isBetween(Duration.ofSeconds(1), Duration.ofSeconds(8));
    }

    @Test
    void snapshotThenLiveUpdates_statusesInOrder_andTheStreamEndsOnDelivery() throws Exception {
        UUID order = placed();
        UUID rider = UUID.randomUUID();
        try (SseClient sse = SseClient.open(port, "/orders/" + order + "/track", TestTokens.customer(CUSTOMER))) {
            assertThat(sse.status).isEqualTo(200);
            Event snapshot = sse.next();
            assertThat(snapshot.name()).isEqualTo("snapshot");
            assertThat(snapshot.data().get("status").asString()).isEqualTo("PENDING");
            assertThat(snapshot.data().has("customerId")).isFalse();

            status(order, "PENDING", "CONFIRMED", t(1));
            assertThat(sse.next().data().get("status").asString()).isEqualTo("CONFIRMED");
            publish(kafka, envelopes, Topics.DISPATCH_EVENTS, order.toString(), new RiderAssigned(order, rider, 420));
            Event assigned = sse.next();
            assertThat(assigned.name()).isEqualTo("rider");
            assertThat(assigned.data().get("etaSeconds").asInt()).isEqualTo(420);
            status(order, "CONFIRMED", "RIDER_ASSIGNED", t(2));
            assertThat(sse.next().data().get("status").asString()).isEqualTo("RIDER_ASSIGNED");
            ping(rider, 17.441, 78.349);
            Event location = sse.next();
            assertThat(location.name()).isEqualTo("location");
            assertThat(location.data().get("lat").asDouble()).isEqualTo(17.441);
            status(order, "RIDER_ASSIGNED", "PICKED_UP", t(3));
            assertThat(sse.next().data().get("status").asString()).isEqualTo("PICKED_UP");
            status(order, "PICKED_UP", "DELIVERED", t(4));
            assertThat(sse.next().data().get("status").asString()).isEqualTo("DELIVERED");
            assertThat(sse.next()).isEqualTo(SseClient.END);                 // the server closed the stream
        }
        publish(kafka, envelopes, Topics.DISPATCH_EVENTS, order.toString(), new OrderDelivered(order, rider, Instant.now()));
        await().atMost(Duration.ofSeconds(30)).until(() -> store.orderOfRider(rider).isEmpty());
        // After delivery, the rider's pings no longer move this order's marker.
        ping(rider, 1.0, 1.0);
        Thread.sleep(1500);
        assertThat(store.find(order).orElseThrow().riderLat()).isEqualTo(17.441);
        // A stream opened after the end gets the final snapshot and closes.
        try (SseClient late = SseClient.open(port, "/orders/" + order + "/track", TestTokens.customer(CUSTOMER))) {
            assertThat(late.next().data().get("status").asString()).isEqualTo("DELIVERED");
            assertThat(late.next()).isEqualTo(SseClient.END);
        }
    }

    @Autowired
    org.springframework.kafka.config.KafkaListenerEndpointRegistry listeners;

    @Test
    void everyListener_consumesInTheServicesOwnGroup() {
        assertThat(listeners.getListenerContainers()).hasSize(3)
                .allSatisfy(container -> assertThat(container.getGroupId()).isEqualTo("tracking-service"));
    }

    @Test
    void onlyTheOrdersCustomerOrOps_otherwiseTheSame404AsAnUnknownOrder() throws Exception {
        UUID order = placed();
        try (SseClient other = SseClient.open(port, "/orders/" + order + "/track", TestTokens.customer("someone-else"));
                SseClient unknown = SseClient.open(port, "/orders/" + UUID.randomUUID() + "/track", TestTokens.customer(CUSTOMER));
                SseClient anonymous = SseClient.open(port, "/orders/" + order + "/track", null);
                SseClient rider = SseClient.open(port, "/orders/" + order + "/track", TestTokens.rider(UUID.randomUUID()));
                SseClient ops = SseClient.open(port, "/orders/" + order + "/track", TestTokens.ops())) {
            assertThat(other.status).isEqualTo(404);
            assertThat(other.errorBody).contains("TRACKING_NOT_FOUND");
            assertThat(unknown.status).isEqualTo(404);
            assertThat(anonymous.status).isEqualTo(401);
            assertThat(rider.status).isEqualTo(403);
            assertThat(ops.status).isEqualTo(200);
            assertThat(ops.next().name()).isEqualTo("snapshot");
        }
    }

    @Test
    void aReplayedOlderStatus_neverOverwritesANewerOne() throws Exception {
        UUID order = placed();
        status(order, "RIDER_ASSIGNED", "PICKED_UP", t(30));
        status(order, "PENDING", "CONFIRMED", t(10));                   // late redelivery / DLT replay
        UUID marker = placed();                                           // same partition order is not guaranteed;
        await().atMost(Duration.ofSeconds(30)).until(() -> store.find(marker).isPresent());   // wait for both topics' work
        Thread.sleep(500);
        assertThat(store.find(order).orElseThrow().status()).isEqualTo("PICKED_UP");
    }

    @Test
    void locationPushesAreThrottledPerOrder_butTheSnapshotKeepsTheLatestPosition() throws Exception {
        UUID order = placed();
        UUID rider = UUID.randomUUID();
        publish(kafka, envelopes, Topics.DISPATCH_EVENTS, order.toString(), new RiderAssigned(order, rider, 300));
        await().atMost(Duration.ofSeconds(30)).until(() -> store.orderOfRider(rider).isPresent());
        // The location pipeline must be live before timing anything (a consumer still joining would make the
        // burst below look throttled to zero — seen once in a full build).
        ping(rider, 16.9, 78.0);
        await().atMost(Duration.ofSeconds(30)).until(() -> store.find(order).orElseThrow().riderLat() != null);
        Thread.sleep(1100);                                               // let that ping's throttle window close
        try (SseClient sse = SseClient.open(port, "/orders/" + order + "/track", TestTokens.customer(CUSTOMER))) {
            sse.next();                                                   // snapshot
            for (int i = 1; i <= 8; i++) {
                ping(rider, 17.0 + i / 1000.0, 78.0);
            }
            List<Event> pushed = sse.drain(Duration.ofMillis(1500)).stream().filter(e -> e.name().equals("location")).toList();
            assertThat(pushed).hasSizeBetween(1, 3);                      // 8 pings in well under 2 intervals
            await().atMost(Duration.ofSeconds(10)).until(() -> Double.valueOf(17.008).equals(store.find(order).orElseThrow().riderLat()));
            assertThat(sse.comments).contains("heartbeat");
        }
    }

    @Test
    void aReplayedOldDelivery_doesNotUnlinkTheRidersNextOrder() {
        UUID rider = UUID.randomUUID();
        UUID first = placed();
        UUID second = placed();
        publish(kafka, envelopes, Topics.DISPATCH_EVENTS, first.toString(), new RiderAssigned(first, rider, 300));
        await().atMost(Duration.ofSeconds(30)).until(() -> store.orderOfRider(rider).equals(java.util.Optional.of(first)));
        publish(kafka, envelopes, Topics.DISPATCH_EVENTS, second.toString(), new RiderAssigned(second, rider, 300));
        await().atMost(Duration.ofSeconds(30)).until(() -> store.orderOfRider(rider).equals(java.util.Optional.of(second)));

        publish(kafka, envelopes, Topics.DISPATCH_EVENTS, first.toString(), new OrderDelivered(first, rider, Instant.now()));
        UUID marker = UUID.randomUUID();
        publish(kafka, envelopes, Topics.DISPATCH_EVENTS, first.toString(), new RiderAssigned(marker, UUID.randomUUID(), 1));
        await().atMost(Duration.ofSeconds(30)).until(() -> store.find(marker).isPresent());   // same partition: processed after
        assertThat(store.orderOfRider(rider)).contains(second);
    }

    @Test
    void notifications_oncePerNotifiableStatus_evenWhenTheEventArrivesTwice() {
        UUID order = placed();
        status(order, "PENDING", "CONFIRMED", t(1));
        status(order, "PENDING", "CONFIRMED", t(1));                    // redelivered (new eventId, same content)
        status(order, "CONFIRMED", "RIDER_ASSIGNED", t(2));              // not notified
        status(order, "RIDER_ASSIGNED", "PICKED_UP", t(3));
        await().atMost(Duration.ofSeconds(30)).until(() -> "PICKED_UP".equals(store.find(order).orElseThrow().status()));
        assertThat(notifications.sent).filteredOn(s -> s.startsWith(order.toString())).containsExactly(
                order + " " + CUSTOMER + " Your order is confirmed and being packed.",
                order + " " + CUSTOMER + " Your order is out for delivery.");
    }
}
