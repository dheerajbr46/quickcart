package com.quickcart.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.client.RestClient;

import com.quickcart.contracts.AssignRider;
import com.quickcart.contracts.AssignmentCancelled;
import com.quickcart.contracts.CancelAssignment;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.OrderDelivered;
import com.quickcart.contracts.OrderPickedUp;
import com.quickcart.contracts.RiderAssigned;
import com.quickcart.contracts.RiderAssignmentFailed;
import com.quickcart.contracts.RiderLocationUpdated;
import com.quickcart.contracts.Topics;
import com.quickcart.web.test.TestTokens;
import com.quickcart.dispatch.application.DispatchService;
import com.quickcart.dispatch.application.OfferExpiryJob;
import com.quickcart.dispatch.application.SearchRetryJob;
import com.quickcart.messaging.MessagingJson;

import tools.jackson.databind.JsonNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "quickcart.dispatch.jobs-enabled=false")
@Import(TestInfrastructure.class)
class DispatchIT {

    static final UUID STORE = UUID.fromString("01954a5e-0000-7000-8000-000000000001");
    static final GeoPoint PICKUP = new GeoPoint(17.4401, 78.3489);
    static final GeoPoint DROPOFF = new GeoPoint(17.4500, 78.3600);
    static final UUID R1 = rider(1);
    static final UUID R2 = rider(2);
    static final UUID R3 = rider(3);

    @LocalServerPort
    int port;
    @Autowired
    DispatchService dispatch;
    @Autowired
    SearchRetryJob retryJob;
    @Autowired
    OfferExpiryJob offerExpiry;
    @Autowired
    org.springframework.transaction.support.TransactionTemplate transactions;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    KafkaTemplate<String, String> kafka;

    RestClient http;

    static UUID rider(int n) {
        return UUID.fromString("01954a5e-1000-7000-8000-%012d".formatted(n));
    }

    @BeforeEach
    void setUp() {
        // Free every rider, close every open job, clear the index: each test starts with nobody available.
        jdbc.update("update assignment set status = 'CANCELLED' where status not in ('DELIVERED', 'FAILED', 'CANCELLED')");
        jdbc.update("update rider set status = 'OFFLINE', current_order_id = null");
        redis.delete(redis.keys("rider*"));
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { }).build();
    }

    @Test
    void twoOrdersOneRider_concurrently_theRiderIsOfferedExactlyOnce() throws Exception {
        online(R1, metresNorthOfPickup(200));
        for (int round = 0; round < 10; round++) {
            UUID a = UUID.randomUUID();
            UUID b = UUID.randomUUID();
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Future<?>> futures = new ArrayList<>();
                for (UUID order : List.of(a, b)) {
                    futures.add(pool.submit(() -> {
                        start.await();
                        assign(order);
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> future : futures) {
                    future.get(1, TimeUnit.MINUTES);
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(List.of(status(a), status(b))).containsExactlyInAnyOrder("OFFERED", "SEARCHING");
            assertThat(jdbc.queryForObject("select count(*) from assignment where rider_id = ? and status = 'OFFERED'",
                    Integer.class, R1)).isOne();
            UUID offered = status(a).equals("OFFERED") ? a : b;
            assertThat(jdbc.queryForObject("select current_order_id from rider where id = ?", UUID.class, R1)).isEqualTo(offered);
            // reset for the next round
            jdbc.update("update assignment set status = 'CANCELLED' where order_id in (?, ?)", a, b);
            jdbc.update("update rider set status = 'AVAILABLE', current_order_id = null where id = ?", R1);
            dispatch.recordLocation(R1, metresNorthOfPickup(200), Instant.now());
        }
    }

    @Test
    void fullDelivery_nearestRiderGetsTheOffer_acceptsPicksUpDelivers() {
        online(R1, metresNorthOfPickup(1500));
        online(R2, metresNorthOfPickup(300));
        UUID order = UUID.randomUUID();

        assign(order);

        assertThat(riderOf(order)).isEqualTo(R2);
        Response offer = get("/riders/" + R2 + "/offer", R2);
        assertThat(offer.status()).isEqualTo(200);
        assertThat(offer.body().get("orderId").asString()).isEqualTo(order.toString());
        assertThat(get("/riders/" + R1 + "/offer", R1).status()).isEqualTo(204);

        assertThat(get("/riders/" + R2 + "/assignment", R2).status()).isEqualTo(204);   // only an offer so far
        assertThat(post("/riders/" + R2 + "/offers/" + order + "/accept", R2).status()).isEqualTo(200);
        assertThat(post("/riders/" + R2 + "/online", R2).status()).isEqualTo(409);   // busy: a restarted app asks...
        Response held = get("/riders/" + R2 + "/assignment", R2);                      // ...what with, and carries on
        assertThat(held.status()).isEqualTo(200);
        assertThat(held.body().get("orderId").asString()).isEqualTo(order.toString());
        assertThat(held.body().get("status").asString()).isEqualTo("ASSIGNED");
        assertThat(get("/riders/" + R2 + "/assignment", R1).status()).isEqualTo(403);  // only the rider themself
        assertThat(post("/riders/" + R2 + "/orders/" + order + "/pickup", R2).status()).isEqualTo(204);
        assertThat(get("/riders/" + R2 + "/assignment", R2).body().get("status").asString()).isEqualTo("PICKED_UP");
        assertThat(post("/riders/" + R2 + "/orders/" + order + "/deliver", R2).status()).isEqualTo(204);
        assertThat(get("/riders/" + R2 + "/assignment", R2).status()).isEqualTo(204);

        List<Record> events = events(order);
        assertThat(events).hasSize(3);
        assertThat(events.get(0)).isInstanceOfSatisfying(RiderAssigned.class, assigned -> {
            assertThat(assigned.riderId()).isEqualTo(R2);
            assertThat(assigned.etaSeconds()).isBetween(200, 400);   // 0.3 km + ~1.6 km at 20 km/h
        });
        assertThat(events.get(1)).isInstanceOf(OrderPickedUp.class);
        assertThat(events.get(2)).isInstanceOf(OrderDelivered.class);
        assertThat(riderStatus(R2)).isEqualTo("AVAILABLE");
        assertThat(redis.opsForGeo().position("riders:available", R2.toString())).isNotEmpty();
    }

    @Test
    void decline_offersTheNextNearest_andNeverReoffersToTheDecliner() {
        online(R1, metresNorthOfPickup(100));
        online(R2, metresNorthOfPickup(600));
        UUID order = UUID.randomUUID();
        assign(order);
        assertThat(riderOf(order)).isEqualTo(R1);

        assertThat(post("/riders/" + R1 + "/offers/" + order + "/decline", R1).status()).isEqualTo(204);

        assertThat(riderOf(order)).isEqualTo(R2);
        assertThat(riderStatus(R1)).isEqualTo("AVAILABLE");
        post("/riders/" + R2 + "/offers/" + order + "/decline", R2);
        assertThat(status(order)).isEqualTo("SEARCHING");   // R1 already declined: not asked again
        assertThat(retryJob.run()).isZero();
    }

    @Test
    void invalidRiderActions_areRejected() {
        online(R1, metresNorthOfPickup(100));
        UUID order = UUID.randomUUID();
        assign(order);

        assertThat(post("/riders/" + R2 + "/offers/" + order + "/accept", R2).code()).isEqualTo("NOT_YOUR_ORDER");
        assertThat(post("/riders/" + R1 + "/offers/" + order + "/accept", R2).status()).isEqualTo(403);
        assertThat(post("/riders/" + R1 + "/orders/" + order + "/pickup", R1).status()).isEqualTo(409);
        assertThat(post("/riders/" + R1 + "/offers/" + order + "/accept", R1).status()).isEqualTo(200);
        assertThat(post("/riders/" + R1 + "/offers/" + order + "/decline", R1).code()).isEqualTo("OFFER_NOT_AVAILABLE");
        assertThat(post("/riders/" + R1 + "/orders/" + order + "/deliver", R1).status()).isEqualTo(409);
        assertThat(post("/riders/" + R1 + "/offline", R1).status()).isEqualTo(409);
        assertThat(post("/riders/" + R1 + "/offers/" + UUID.randomUUID() + "/accept", R1).status()).isEqualTo(404);
    }

    /**
     * B36: the rider's first call succeeded but the answer was lost (gateway error, timeout), so the app retries.
     * A retry must succeed again without a second event; a 409 made the simulator drop the order, which then sat in
     * RIDER_ASSIGNED / PICKED_UP forever with its rider marked busy.
     */
    @Test
    void retriedRiderActions_succeedAgain_andEmitOneEventEach() {
        online(R1, metresNorthOfPickup(100));
        UUID order = UUID.randomUUID();
        assign(order);

        for (int attempt = 0; attempt < 2; attempt++) {
            Response accepted = post("/riders/" + R1 + "/offers/" + order + "/accept", R1);
            assertThat(accepted.status()).isEqualTo(200);
            assertThat(accepted.body().get("status").asString()).isEqualTo("ASSIGNED");
        }
        assertThat(post("/riders/" + R1 + "/orders/" + order + "/pickup", R1).status()).isEqualTo(204);
        assertThat(post("/riders/" + R1 + "/orders/" + order + "/pickup", R1).status()).isEqualTo(204);
        assertThat(post("/riders/" + R1 + "/offers/" + order + "/accept", R1).code()).isEqualTo("OFFER_NOT_AVAILABLE");  // stale
        assertThat(post("/riders/" + R1 + "/orders/" + order + "/deliver", R1).status()).isEqualTo(204);
        assertThat(post("/riders/" + R1 + "/orders/" + order + "/deliver", R1).status()).isEqualTo(204);
        assertThat(post("/riders/" + R1 + "/orders/" + order + "/pickup", R1).code()).isEqualTo("INVALID_STATE");     // stale

        assertThat(events(order)).map(e -> e.getClass().getSimpleName())
                .containsExactly("RiderAssigned", "OrderPickedUp", "OrderDelivered");
        assertThat(riderStatus(R1)).isEqualTo("AVAILABLE");
    }

    @Test
    void acceptAfterTheOfferExpired_is409() {
        online(R1, metresNorthOfPickup(100));
        UUID order = UUID.randomUUID();
        assign(order);
        jdbc.update("update assignment set offer_expires_at = now() - interval '1 second' where order_id = ?", order);

        assertThat(post("/riders/" + R1 + "/offers/" + order + "/accept", R1).code()).isEqualTo("OFFER_NOT_AVAILABLE");
        assertThat(get("/riders/" + R1 + "/offer", R1).status()).isEqualTo(204);
    }

    @Test
    void offerExpiryJob_movesTheOrderToTheNextNearest() {
        online(R1, metresNorthOfPickup(100));
        online(R2, metresNorthOfPickup(600));
        UUID order = UUID.randomUUID();
        assign(order);
        assertThat(offerExpiry.run()).isZero();   // not expired yet

        jdbc.update("update assignment set offer_expires_at = now() - interval '1 second' where order_id = ?", order);
        assertThat(offerExpiry.run()).isOne();

        assertThat(riderOf(order)).isEqualTo(R2);
        assertThat(riderStatus(R1)).isEqualTo("AVAILABLE");
        assertThat(post("/riders/" + R1 + "/offers/" + order + "/accept", R1).code()).isEqualTo("NOT_YOUR_ORDER");
    }

    @Test
    void offerExpiry_skipsAnOfferWhoseRowIsLocked_byARiderActingOnItRightNow() throws Exception {
        online(R1, metresNorthOfPickup(100));
        UUID order = UUID.randomUUID();
        assign(order);
        jdbc.update("update assignment set offer_expires_at = now() - interval '1 second' where order_id = ?", order);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<?> holder = pool.submit(() -> transactions.executeWithoutResult(status -> {
            jdbc.queryForList("select id from assignment where order_id = ? for update", order);
            locked.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        try {
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            long started = System.nanoTime();
            assertThat(dispatch.expireOffer(order)).isFalse();   // skipped, not blocked
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
            assertThat(status(order)).isEqualTo("OFFERED");
        } finally {
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
            pool.shutdown();
        }
        assertThat(dispatch.expireOffer(order)).isTrue();   // next pass
        assertThat(status(order)).isEqualTo("SEARCHING");
    }

    @Test
    void declineAfterTheSearchDeadline_failsTheAssignment() {
        online(R1, metresNorthOfPickup(100));
        online(R2, metresNorthOfPickup(600));
        UUID order = UUID.randomUUID();
        assign(order);
        jdbc.update("update assignment set search_deadline = now() - interval '1 second' where order_id = ?", order);

        post("/riders/" + R1 + "/offers/" + order + "/decline", R1);

        assertThat(status(order)).isEqualTo("FAILED");
        assertThat(riderStatus(R2)).isEqualTo("AVAILABLE");   // not offered: the search is over
        assertThat(events(order)).containsExactly(new RiderAssignmentFailed(order, "NO_RIDERS_AVAILABLE"));
        assign(order);   // a redelivered AssignRider re-announces the failure
        assertThat(events(order)).hasSize(2).allMatch(new RiderAssignmentFailed(order, "NO_RIDERS_AVAILABLE")::equals);
    }

    @Test
    void retryJob_failsSearchesPastTheirDeadline_once() {
        UUID order = UUID.randomUUID();
        assign(order);
        jdbc.update("update assignment set search_deadline = now() - interval '1 second' where order_id = ?", order);

        retryJob.run();
        retryJob.run();

        assertThat(status(order)).isEqualTo("FAILED");
        assertThat(events(order)).containsExactly(new RiderAssignmentFailed(order, "NO_RIDERS_AVAILABLE"));
    }

    @Test
    void noRiders_staysSearching_untilOneComesOnline_thenTheRetryJobOffers() {
        UUID order = UUID.randomUUID();
        assign(order);
        assertThat(status(order)).isEqualTo("SEARCHING");

        online(R3, metresNorthOfPickup(500));
        assertThat(retryJob.run()).isOne();

        assertThat(riderOf(order)).isEqualTo(R3);
    }

    @Test
    void staleRiders_outsideTheRadius_andOfflineRiders_areNotOffered() {
        online(R1, metresNorthOfPickup(100));
        redis.delete("rider:last:" + R1);                 // app stopped reporting
        online(R2, metresNorthOfPickup(5000));            // outside 3 km
        post("/riders/" + R3 + "/online", R3);            // online, but no location yet
        UUID order = UUID.randomUUID();

        assign(order);

        assertThat(status(order)).isEqualTo("SEARCHING");
        assertThat(redis.opsForGeo().position("riders:available", R1.toString()).getFirst()).isNull();
    }

    @Test
    void cancelAssignment_freesTheRider_andAlwaysAcks() {
        online(R1, metresNorthOfPickup(100));
        UUID order = UUID.randomUUID();
        UUID never = UUID.randomUUID();
        assign(order);

        dispatch.cancel(envelope(order, new CancelAssignment(order, "NO_RIDER")), new CancelAssignment(order, "NO_RIDER"));
        dispatch.cancel(envelope(never, new CancelAssignment(never, "x")), new CancelAssignment(never, "x"));

        assertThat(status(order)).isEqualTo("CANCELLED");
        assertThat(riderStatus(R1)).isEqualTo("AVAILABLE");
        assertThat(events(order)).containsExactly(new AssignmentCancelled(order, R1));
        assertThat(events(never)).containsExactly(new AssignmentCancelled(never, null));
    }

    /** B39: a cancel that raced the pickup is refused, and the facts are re-announced so the saga goes forward. */
    @Test
    void cancelAfterPickupOrDelivery_isRefused_andReannouncesWhatHappened() {
        online(R1, metresNorthOfPickup(100));
        online(R2, metresNorthOfPickup(200));
        UUID pickedUp = UUID.randomUUID();
        UUID delivered = UUID.randomUUID();
        assign(pickedUp);
        post("/riders/" + R1 + "/offers/" + pickedUp + "/accept", R1);
        post("/riders/" + R1 + "/orders/" + pickedUp + "/pickup", R1);
        assign(delivered);
        post("/riders/" + R2 + "/offers/" + delivered + "/accept", R2);
        post("/riders/" + R2 + "/orders/" + delivered + "/pickup", R2);
        post("/riders/" + R2 + "/orders/" + delivered + "/deliver", R2);

        dispatch.cancel(envelope(pickedUp, new CancelAssignment(pickedUp, "RIDER_TIMEOUT")), new CancelAssignment(pickedUp, "RIDER_TIMEOUT"));
        dispatch.cancel(envelope(delivered, new CancelAssignment(delivered, "RIDER_TIMEOUT")), new CancelAssignment(delivered, "RIDER_TIMEOUT"));

        assertThat(status(pickedUp)).isEqualTo("PICKED_UP");
        assertThat(status(delivered)).isEqualTo("DELIVERED");
        assertThat(riderStatus(R1)).isEqualTo("ASSIGNED");   // still carrying the order
        assertThat(events(pickedUp)).map(e -> e.getClass().getSimpleName())
                .containsExactly("RiderAssigned", "OrderPickedUp", "OrderPickedUp");
        assertThat(events(delivered)).map(e -> e.getClass().getSimpleName())
                .containsExactly("RiderAssigned", "OrderPickedUp", "OrderDelivered", "OrderPickedUp", "OrderDelivered");
        assertThat(events(delivered)).noneMatch(AssignmentCancelled.class::isInstance);
    }

    @Test
    void duplicateAssignRider_createsOneAssignment() {
        online(R1, metresNorthOfPickup(100));
        UUID order = UUID.randomUUID();

        assign(order);
        assign(order);

        assertThat(jdbc.queryForObject("select count(*) from assignment where order_id = ?", Integer.class, order)).isOne();
        assertThat(jdbc.queryForObject("select count(*) from offer_log where outcome = 'OFFERED' and assignment_id = "
                + "(select id from assignment where order_id = ?)", Integer.class, order)).isOne();
    }

    @Test
    void locationPingsFromKafka_feedTheIndex_andCommandsFromKafkaAreHandled() {
        post("/riders/" + R1 + "/online", R1);
        GeoPoint at = metresNorthOfPickup(250);
        EventEnvelope ping = envelopes.wrap(new RiderLocationUpdated(R1, at.lat(), at.lng(), Instant.now(), null),
                R1.toString(), UUID.randomUUID(), null);
        kafka.send(Topics.RIDER_LOCATIONS, R1.toString(), MessagingJson.MAPPER.writeValueAsString(ping)).join();
        await().atMost(Duration.ofSeconds(30)).until(() -> !redis.opsForGeo().position("riders:available", R1.toString()).isEmpty()
                && redis.opsForGeo().position("riders:available", R1.toString()).getFirst() != null);

        UUID order = UUID.randomUUID();
        EventEnvelope command = envelope(order, new AssignRider(order, STORE, PICKUP, DROPOFF));
        kafka.send(Topics.DISPATCH_COMMANDS, order.toString(), MessagingJson.MAPPER.writeValueAsString(command)).join();

        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.queryForObject(
                "select count(*) from assignment where order_id = ? and status = 'OFFERED'", Integer.class, order) == 1);
    }

    // --- helpers

    record Response(int status, JsonNode body) {
        String code() {
            return body.get("code").asString();
        }
    }

    private void online(UUID rider, GeoPoint at) {
        assertThat(post("/riders/" + rider + "/online", rider).status()).isEqualTo(204);
        dispatch.recordLocation(rider, at, Instant.now());
    }

    private void assign(UUID order) {
        dispatch.assign(envelope(order, new AssignRider(order, STORE, PICKUP, DROPOFF)), new AssignRider(order, STORE, PICKUP, DROPOFF));
    }

    private EventEnvelope envelope(UUID order, Record payload) {
        return envelopes.wrap(payload, order.toString(), order, null);
    }

    private static GeoPoint metresNorthOfPickup(double metres) {
        return new GeoPoint(PICKUP.lat() + metres / 111_195.0, PICKUP.lng());
    }

    private String status(UUID order) {
        return jdbc.queryForObject("select status from assignment where order_id = ?", String.class, order);
    }

    private UUID riderOf(UUID order) {
        return jdbc.queryForObject("select rider_id from assignment where order_id = ? and status = 'OFFERED'", UUID.class, order);
    }

    private String riderStatus(UUID rider) {
        return jdbc.queryForObject("select status from rider where id = ?", String.class, rider);
    }

    private List<Record> events(UUID order) {
        return jdbc.query("select payload::text from outbox where topic = 'dispatch.events' and message_key = ? order by seq",
                (rs, n) -> envelopes.payloadOf(MessagingJson.MAPPER.readValue(rs.getString(1), EventEnvelope.class)), order.toString());
    }

    @Test
    void everyListener_consumesInTheServicesOwnGroup(
            @Autowired org.springframework.kafka.config.KafkaListenerEndpointRegistry listeners) {
        // A listener id silently becomes the group id unless idIsGroup = false (bug-log B29).
        assertThat(listeners.getListenerContainers()).isNotEmpty()
                .allSatisfy(container -> assertThat(container.getGroupId()).isEqualTo("dispatch-service"));
    }

    @Test
    void riderApi_riderIsTheTokenSubject_andActsOnlyForThemselves() {
        Response forSomeoneElse = http.post().uri("/riders/" + R2 + "/online").header("Authorization", TestTokens.rider(R1))
                .exchange((request, response) -> new Response(response.getStatusCode().value(), body(response.getBody())));
        assertThat(forSomeoneElse.status()).isEqualTo(403);
        assertThat(forSomeoneElse.body().get("code").asString()).isEqualTo("NOT_YOUR_RIDER");
        Response customer = http.post().uri("/riders/" + R1 + "/online")
                .header("Authorization", TestTokens.bearer(R1.toString(), "customer"))
                .exchange((request, response) -> new Response(response.getStatusCode().value(), body(response.getBody())));
        assertThat(customer.status()).isEqualTo(403);
        assertThat(customer.body().get("code").asString()).isEqualTo("FORBIDDEN");
        assertThat(http.post().uri("/riders/" + R1 + "/online")
                .<Integer>exchange((request, response) -> response.getStatusCode().value())).isEqualTo(401);
        assertThat(riderStatus(R2)).isEqualTo("OFFLINE");
    }

    private Response post(String path, UUID caller) {
        return http.post().uri(path).header("Authorization", TestTokens.rider(caller))
                .exchange((request, response) -> new Response(response.getStatusCode().value(), body(response.getBody())));
    }

    private Response get(String path, UUID caller) {
        return http.get().uri(path).header("Authorization", TestTokens.rider(caller))
                .exchange((request, response) -> new Response(response.getStatusCode().value(), body(response.getBody())));
    }

    private static JsonNode body(java.io.InputStream in) throws java.io.IOException {
        byte[] bytes = in.readAllBytes();
        return bytes.length == 0 ? null : MessagingJson.MAPPER.readTree(bytes);
    }
}
