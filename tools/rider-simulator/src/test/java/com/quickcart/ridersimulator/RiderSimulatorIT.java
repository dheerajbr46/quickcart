package com.quickcart.ridersimulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.kafka.KafkaContainer;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.RiderLocationUpdated;
import com.quickcart.contracts.Topics;
import com.quickcart.ridersimulator.config.WireJson;
import com.quickcart.ridersimulator.sim.RiderFleet;

import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "quickcart.sim.riders=2",
        "quickcart.sim.tick=50ms",
        "quickcart.sim.ping-interval=100ms",
        "quickcart.sim.poll-interval=100ms",
        "quickcart.sim.accept-rate=1",
        "quickcart.sim.decision-delay-min=10ms",
        "quickcart.sim.decision-delay-max=20ms",
        "quickcart.sim.speed-multiplier=50",
        "quickcart.sim.idle-radius-metres=200"})
@Import(RiderSimulatorIT.Topic.class)
class RiderSimulatorIT {

    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");
    static final FakeDispatch DISPATCH = new FakeDispatch();
    static final GeoPoint GACHIBOWLI = new GeoPoint(17.4401, 78.3489);
    static final UUID R1 = RiderFleet.riderId(1);
    static final UUID R2 = RiderFleet.riderId(2);

    static {
        KAFKA.start();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Topic {
        @Bean
        NewTopic riderLocationsTopic() {
            return new NewTopic(Topics.RIDER_LOCATIONS, 6, (short) 1);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("quickcart.sim.dispatch-base-url", DISPATCH::baseUrl);
        registry.add("quickcart.sim.auth.token-url", () -> DISPATCH.baseUrl() + "/token");
        registry.add("quickcart.sim.auth.client-secret", () -> FakeDispatch.CLIENT_SECRET);
        registry.add("quickcart.sim.auth.password", () -> FakeDispatch.PASSWORD);
    }

    @LocalServerPort
    int port;
    @Autowired
    EnvelopeFactory envelopes;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { }).build();
    }

    @Test
    void ridersGoOnline_acceptTheOffer_rideToStoreAndCustomer_andPublishTheirPositions() {
        await().atMost(Duration.ofSeconds(20)).until(() -> DISPATCH.calls.containsAll(List.of("online " + R1, "online " + R2)));
        UUID order = UUID.randomUUID();
        GeoPoint dropoff = new GeoPoint(GACHIBOWLI.lat() + 1000 / 111_195.0, GACHIBOWLI.lng());

        DISPATCH.offer(R1, order, GACHIBOWLI, dropoff);

        await().atMost(Duration.ofSeconds(30)).until(() -> DISPATCH.calls.contains("deliver " + R1 + " " + order));
        assertThat(DISPATCH.callsOf(R1)).containsSubsequence("online " + R1, "accept " + R1 + " " + order,
                "pickup " + R1 + " " + order, "deliver " + R1 + " " + order);

        List<RiderLocationUpdated> pings = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = consumer()) {
            consumer.subscribe(List.of(Topics.RIDER_LOCATIONS));
            await().atMost(Duration.ofSeconds(30)).pollInSameThread().until(() -> {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(200))) {
                    EventEnvelope envelope = WireJson.MAPPER.readValue(record.value(), EventEnvelope.class);
                    RiderLocationUpdated ping = (RiderLocationUpdated) envelopes.payloadOf(envelope);
                    assertThat(record.key()).isEqualTo(ping.riderId().toString()).isEqualTo(envelope.aggregateId());
                    pings.add(ping);
                }
                return pings.stream().anyMatch(p -> order.equals(p.activeOrderId()))
                        && pings.stream().anyMatch(p -> p.riderId().equals(R2));
            });
        }
        assertThat(pings).filteredOn(p -> p.riderId().equals(R2)).allSatisfy(p -> {
            assertThat(p.activeOrderId()).isNull();
            assertThat(new GeoPoint(p.lat(), p.lng()).distanceMetresTo(new GeoPoint(17.4483, 78.3915))).isLessThan(201);
        });
    }

    @Test
    void eachRiderLogsInAsItself_reusesItsToken_andLogsInAgainWhenTheTokenIsRejected() {
        await().atMost(Duration.ofSeconds(20)).until(() -> DISPATCH.calls.containsAll(List.of("online " + R1, "online " + R2)));
        // Riders poll every 100 ms; with a cached 15-minute token that is one login each, not one per call.
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3))
                .until(() -> DISPATCH.logins.stream().filter("rider1"::equals).count() == 1);
        assertThat(DISPATCH.logins).contains("rider2");

        DISPATCH.revokeTokensOf(R1);
        await().atMost(Duration.ofSeconds(10))
                .until(() -> DISPATCH.logins.stream().filter("rider1"::equals).count() == 2);
        UUID order = UUID.randomUUID();
        DISPATCH.offer(R1, order, GACHIBOWLI, new GeoPoint(GACHIBOWLI.lat() + 0.002, GACHIBOWLI.lng()));
        await().atMost(Duration.ofSeconds(30)).until(() -> DISPATCH.calls.contains("accept " + R1 + " " + order));
    }

    @Test
    void adminEndpoints_resizeTheFleet_changeSpeed_andValidate() {
        try {
            assertThat(http.post().uri("/admin/riders?count=3").retrieve().body(JsonNode.class)).hasSize(3);
            await().atMost(Duration.ofSeconds(20)).until(() -> DISPATCH.calls.contains("online " + RiderFleet.riderId(3)));

            assertThat(http.post().uri("/admin/riders?count=31").retrieve().toEntity(JsonNode.class).getStatusCode().value())
                    .isEqualTo(400);
            assertThat(http.post().uri("/admin/speed?multiplier=0").retrieve().toEntity(JsonNode.class).getBody()
                    .get("code").asString()).isEqualTo("VALIDATION_FAILED");
            assertThat(http.post().uri("/admin/speed?multiplier=50").retrieve().body(JsonNode.class)
                    .get("multiplier").asDouble()).isEqualTo(50);
        } finally {
            http.post().uri("/admin/riders?count=2").retrieve().toBodilessEntity();
        }
        await().atMost(Duration.ofSeconds(20)).until(() -> DISPATCH.calls.contains("offline " + RiderFleet.riderId(3)));
        assertThat(http.get().uri("/admin/riders").retrieve().body(JsonNode.class)).hasSize(2);
    }

    private static KafkaConsumer<String, String> consumer() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        return new KafkaConsumer<>(props);
    }
}
