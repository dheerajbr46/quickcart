package com.quickcart.dispatch;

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
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import com.quickcart.contracts.AssignRider;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.RiderAssignmentFailed;
import com.quickcart.web.test.TestTokens;
import com.quickcart.dispatch.application.DispatchService;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.contracts.EventEnvelope;

/**
 * Dispatch failure paths with the real scheduled jobs and shortened timings: offers expire after 1s, the search gives
 * up after 4s, both jobs run every 200ms.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "quickcart.dispatch.jobs-enabled=true",
        "quickcart.dispatch.offer-ttl=1s",
        "quickcart.dispatch.search-timeout=4s",
        "quickcart.dispatch.retry-interval=200ms",
        "quickcart.dispatch.expiry-interval=200ms"})
@Import(TestInfrastructure.class)
class DispatchFailuresIT {

    static final UUID STORE = UUID.fromString("01954a5e-0000-7000-8000-000000000001");
    static final GeoPoint PICKUP = new GeoPoint(17.4401, 78.3489);
    static final GeoPoint DROPOFF = new GeoPoint(17.4500, 78.3600);
    static final UUID R1 = DispatchIT.rider(1);
    static final UUID R2 = DispatchIT.rider(2);

    @LocalServerPort
    int port;
    @Autowired
    DispatchService dispatch;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    StringRedisTemplate redis;

    RestClient http;

    @BeforeEach
    void setUp() {
        jdbc.update("update assignment set status = 'CANCELLED' where status not in ('DELIVERED', 'FAILED', 'CANCELLED')");
        jdbc.update("update rider set status = 'OFFLINE', current_order_id = null");
        redis.delete(redis.keys("rider*"));
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { }).build();
    }

    @Test
    void unansweredOffer_expires_nextNearestGetsIt_thenNoOneIsLeft_andTheSearchFailsOnce() {
        online(R1, metresNorthOfPickup(100));
        online(R2, metresNorthOfPickup(600));
        UUID order = UUID.randomUUID();
        assign(order);
        assertThat(offeredTo(order)).containsExactly(R1);

        await().atMost(Duration.ofSeconds(3)).until(() -> offeredTo(order).equals(List.of(R2)));
        assertThat(riderStatus(R1)).isEqualTo("AVAILABLE");
        assertThat(redis.opsForGeo().position("riders:available", R1.toString())).isNotEmpty();

        await().atMost(Duration.ofSeconds(6)).until(() -> "FAILED".equals(status(order)));
        assertThat(offerLog(order)).containsExactly("OFFERED:" + R1, "TIMEOUT:" + R1, "OFFERED:" + R2, "TIMEOUT:" + R2);
        assertThat(riderStatus(R1)).isEqualTo("AVAILABLE");
        assertThat(riderStatus(R2)).isEqualTo("AVAILABLE");
        await().pollDelay(Duration.ofMillis(600)).until(() -> true);   // a few more job passes
        assertThat(events(order)).containsExactly(new RiderAssignmentFailed(order, "NO_RIDERS_AVAILABLE"));
    }

    @Test
    void noRiders_failsAfterTheSearchDeadline_notBefore() {
        UUID order = UUID.randomUUID();
        Instant started = Instant.now();
        assign(order);

        await().atMost(Duration.ofSeconds(7)).until(() -> "FAILED".equals(status(order)));

        assertThat(Duration.between(started, Instant.now())).isGreaterThanOrEqualTo(Duration.ofMillis(3_900));
        assertThat(events(order)).containsExactly(new RiderAssignmentFailed(order, "NO_RIDERS_AVAILABLE"));
        assertThat(jdbc.queryForObject("select rider_id is null from assignment where order_id = ?", Boolean.class, order)).isTrue();
    }

    @Test
    void anAcceptedOffer_isNotExpired() {
        online(R1, metresNorthOfPickup(100));
        UUID order = UUID.randomUUID();
        assign(order);

        assertThat(http.post().uri("/riders/" + R1 + "/offers/" + order + "/accept").header("Authorization", TestTokens.rider(R1))
                .<Integer>exchange((request, response) -> response.getStatusCode().value())).isEqualTo(200);
        await().pollDelay(Duration.ofMillis(1_800)).until(() -> true);   // past the offer TTL, several expiry passes

        assertThat(status(order)).isEqualTo("ASSIGNED");
        assertThat(riderStatus(R1)).isEqualTo("ASSIGNED");
        assertThat(offerLog(order)).containsExactly("OFFERED:" + R1, "ACCEPTED:" + R1);
    }

    // --- helpers

    private void online(UUID rider, GeoPoint at) {
        assertThat(http.post().uri("/riders/" + rider + "/online").header("Authorization", TestTokens.rider(rider))
                .<Integer>exchange((request, response) -> response.getStatusCode().value())).isEqualTo(204);
        dispatch.recordLocation(rider, at, Instant.now());
    }

    private void assign(UUID order) {
        AssignRider command = new AssignRider(order, STORE, PICKUP, DROPOFF);
        dispatch.assign(envelopes.wrap(command, order.toString(), order, null), command);
    }

    private static GeoPoint metresNorthOfPickup(double metres) {
        return new GeoPoint(PICKUP.lat() + metres / 111_195.0, PICKUP.lng());
    }

    private String status(UUID order) {
        return jdbc.queryForObject("select status from assignment where order_id = ?", String.class, order);
    }

    private List<UUID> offeredTo(UUID order) {
        return jdbc.queryForList("select rider_id from assignment where order_id = ? and status = 'OFFERED'", UUID.class, order);
    }

    private List<String> offerLog(UUID order) {
        return jdbc.queryForList("""
                select l.outcome || ':' || l.rider_id from offer_log l join assignment a on a.id = l.assignment_id
                 where a.order_id = ? order by l.id
                """, String.class, order);
    }

    private String riderStatus(UUID rider) {
        return jdbc.queryForObject("select status from rider where id = ?", String.class, rider);
    }

    private List<Record> events(UUID order) {
        return jdbc.query("select payload::text from outbox where topic = 'dispatch.events' and message_key = ? order by seq",
                (rs, n) -> envelopes.payloadOf(MessagingJson.MAPPER.readValue(rs.getString(1), EventEnvelope.class)), order.toString());
    }
}
