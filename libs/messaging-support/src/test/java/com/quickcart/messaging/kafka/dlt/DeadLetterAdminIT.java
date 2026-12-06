package com.quickcart.messaging.kafka.dlt;

import static com.quickcart.messaging.TestInfrastructure.LISTENER_TOPIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.sql.DataSource;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.client.RestClient;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.ReleaseStock;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.messaging.TestInfrastructure;
import com.quickcart.messaging.kafka.RecordingListenerAccess;

import tools.jackson.databind.JsonNode;

/**
 * Dead-letter admin over HTTP, against real Kafka and Postgres (ADR-0011): list, replay after a fix, double replay,
 * replay without a fix, discard, replay-pending, and isolation from other consumer groups.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestInfrastructure.class)
class DeadLetterAdminIT {

    static final String DLT = LISTENER_TOPIC + ".DLT";
    static final Duration WAIT = Duration.ofSeconds(30);

    @LocalServerPort
    int port;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    DataSource dataSource;

    RestClient http;
    JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        RecordingListenerAccess.setFixed(false);
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { }).build();
        jdbc = new JdbcTemplate(dataSource);
    }

    @Test
    void aFailedMessage_isListed_withWhereItCameFrom_andWhy() {
        EventEnvelope envelope = failing();

        JsonNode entry = awaitEntry(envelope.eventId());

        assertThat(entry.get("status").asString()).isEqualTo("PENDING");
        assertThat(entry.get("topic").asString()).isEqualTo(DLT);
        assertThat(entry.get("originalTopic").asString()).isEqualTo(LISTENER_TOPIC);
        assertThat(entry.get("originalPartition").isNumber()).isTrue();
        assertThat(entry.get("originalOffset").isNumber()).isTrue();
        assertThat(entry.get("consumerGroup").asString()).isEqualTo("messaging-it");
        assertThat(entry.get("exception").asString()).isEqualTo(IllegalStateException.class.getName());
        assertThat(entry.get("exceptionMessage").asString()).contains("bug not fixed yet");
        assertThat(entry.get("eventType").asString()).isEqualTo("ReleaseStock");
        assertThat(entry.get("key").asString()).isEqualTo(envelope.aggregateId());
        assertThat(get("/admin/dlt").body().get("topics").get(DLT).get(0).asString()).isEqualTo("messaging-it");
    }

    @Test
    void afterTheFix_replay_appliesItOnce_andItCannotBeReplayedAgain() {
        EventEnvelope envelope = failing();
        JsonNode entry = awaitEntry(envelope.eventId());
        RecordingListenerAccess.setFixed(true);

        Response replayed = post(path(entry) + "/replay", null);

        assertThat(replayed.status()).isEqualTo(200);
        assertThat(replayed.body().get("status").asString()).isEqualTo("REPLAYED");
        assertThat(replayed.body().get("note").asString()).startsWith("replayed to " + LISTENER_TOPIC + "-");
        await().atMost(WAIT).until(() -> RecordingListenerAccess.applied(envelope.eventId()) == 1);
        Response again = post(path(entry) + "/replay", null);
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.body().get("code").asString()).isEqualTo("ALREADY_HANDLED");
        assertThat(entryFor(envelope.eventId()).get("status").asString()).isEqualTo("REPLAYED");
    }

    @Test
    void twoOperatorsReplayingAtOnce_mayBothSend_butTheEventIsAppliedOnce() throws Exception {
        EventEnvelope envelope = failing();
        JsonNode entry = awaitEntry(envelope.eventId());
        RecordingListenerAccess.setFixed(true);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<Response>> results = new ArrayList<>();
        Callable<Response> replay = () -> post(path(entry) + "/replay", null);
        results.add(pool.submit(replay));
        results.add(pool.submit(replay));
        List<Integer> statuses = new ArrayList<>();
        for (Future<Response> result : results) {
            statuses.add(result.get().status());
        }
        pool.shutdown();

        assertThat(statuses).contains(200).allMatch(s -> s == 200 || s == 409);
        await().atMost(WAIT).until(() -> RecordingListenerAccess.applied(envelope.eventId()) == 1);
        await().pollDelay(Duration.ofSeconds(1)).until(() -> true);   // let a second copy, if sent, arrive
        assertThat(RecordingListenerAccess.applied(envelope.eventId())).isOne();
        assertThat(jdbc.queryForObject("select count(*) from dead_letter_action where dlt_topic = ? and dlt_offset = ?",
                Integer.class, DLT, entry.get("offset").asLong())).isOne();
    }

    @Test
    void replayWithoutAFix_failsAgain_andTheNewDeadLetterPointsBackToTheOld() {
        EventEnvelope envelope = failing();
        JsonNode first = awaitEntry(envelope.eventId());

        assertThat(post(path(first) + "/replay", null).status()).isEqualTo(200);

        String origin = DLT + "-" + first.get("partition").asInt() + "@" + first.get("offset").asLong();
        await().atMost(WAIT).until(() -> entriesFor(envelope.eventId()).stream()
                .anyMatch(e -> origin.equals(e.path("replayedFrom").asString(null))));
        assertThat(entriesFor(envelope.eventId())).extracting(e -> e.get("status").asString())
                .containsExactly("REPLAYED", "PENDING");
    }

    @Test
    void discard_needsAReason_andThenTheRecordCannotBeReplayed() {
        EventEnvelope envelope = failing();
        JsonNode entry = awaitEntry(envelope.eventId());

        Response noReason = post(path(entry) + "/discard", Map.of());
        assertThat(noReason.status()).isEqualTo(400);
        assertThat(noReason.body().get("code").asString()).isEqualTo("REASON_REQUIRED");

        Response discarded = post(path(entry) + "/discard", Map.of("reason", "order was cancelled by support"));
        assertThat(discarded.status()).isEqualTo(200);
        assertThat(entryFor(envelope.eventId()).get("status").asString()).isEqualTo("DISCARDED");
        assertThat(entryFor(envelope.eventId()).get("note").asString()).isEqualTo("order was cancelled by support");
        assertThat(post(path(entry) + "/replay", null).status()).isEqualTo(409);
        assertThat(RecordingListenerAccess.applied(envelope.eventId())).isZero();
    }

    @Test
    void replayPending_replaysEveryPendingRecord_butNotDiscardedOnes() {
        EventEnvelope keep = failing();
        EventEnvelope drop = failing();
        awaitEntry(keep.eventId());
        JsonNode dropped = awaitEntry(drop.eventId());
        post(path(dropped) + "/discard", Map.of("reason", "duplicate of another order"));
        RecordingListenerAccess.setFixed(true);

        Response response = post("/admin/dlt/" + DLT + "/replay-pending", null);

        assertThat(response.status()).isEqualTo(200);
        await().atMost(WAIT).until(() -> RecordingListenerAccess.applied(keep.eventId()) == 1);
        assertThat(RecordingListenerAccess.applied(drop.eventId())).isZero();
        assertThat(get("/admin/dlt?status=PENDING").body().get("entries").valueStream()
                .map(e -> e.get("eventId").asString(null))).doesNotContain(keep.eventId().toString());
    }

    @Test
    void unknownTopicOrOffset_is404_andOtherConsumerGroupsFailuresAreNotOurs() throws Exception {
        assertThat(post("/admin/dlt/inventory.commands.DLT/0/0/replay", null).body().get("code").asString())
                .isEqualTo("UNKNOWN_DLT_TOPIC");
        assertThat(post("/admin/dlt/" + DLT + "/0/999999/replay", null).body().get("code").asString())
                .isEqualTo("DLT_RECORD_NOT_FOUND");

        String marker = UUID.randomUUID().toString();
        ProducerRecord<String, String> foreign = new ProducerRecord<>(DLT, "k", "{\"eventId\":\"" + marker + "\"}");
        foreign.headers().add("kafka_dlt-original-consumer-group", "another-service".getBytes(StandardCharsets.UTF_8));
        long offset = kafka.send(foreign).get().getRecordMetadata().offset();
        UUID ours = failing().eventId();
        awaitEntry(ours);   // the DLT has been read past the foreign record

        assertThat(get("/admin/dlt").body().get("entries").valueStream().map(e -> e.get("eventId").asString(null)))
                .doesNotContain(marker);
        assertThat(post("/admin/dlt/" + DLT + "/0/" + offset + "/replay", null).status()).isEqualTo(404);
    }

    // --- helpers

    record Response(int status, JsonNode body) {
    }

    private EventEnvelope failing() {
        UUID order = UUID.randomUUID();
        EventEnvelope envelope = envelopes.wrap(new ReleaseStock(order, RecordingListenerAccess.FAIL_UNTIL_FIXED),
                order.toString(), order, null);
        kafka.send(LISTENER_TOPIC, order.toString(), MessagingJson.MAPPER.writeValueAsString(envelope));
        return envelope;
    }

    private JsonNode awaitEntry(UUID eventId) {
        await().atMost(WAIT).pollInterval(Duration.ofMillis(300)).until(() -> !entriesFor(eventId).isEmpty());
        return entryFor(eventId);
    }

    private JsonNode entryFor(UUID eventId) {
        return entriesFor(eventId).getFirst();
    }

    private List<JsonNode> entriesFor(UUID eventId) {
        Response list = get("/admin/dlt");
        // Reading the DLT can time out on a loaded machine (seen once, B35): fail with the answer, not an NPE.
        assertThat(list.status()).as("GET /admin/dlt -> %s", list.body()).isEqualTo(200);
        return list.body().get("entries").valueStream()
                .filter(e -> eventId.toString().equals(e.path("eventId").asString(null))).toList();
    }

    private static String path(JsonNode entry) {
        return "/admin/dlt/" + entry.get("topic").asString() + "/" + entry.get("partition").asInt() + "/"
                + entry.get("offset").asLong();
    }

    private Response get(String path) {
        return http.get().uri(path).exchange((request, response) -> new Response(response.getStatusCode().value(),
                read(response.getBody().readAllBytes())));
    }

    private Response post(String path, Object body) {
        var spec = http.post().uri(path);
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.exchange((request, response) -> new Response(response.getStatusCode().value(),
                read(response.getBody().readAllBytes())));
    }

    private static JsonNode read(byte[] bytes) {
        return bytes.length == 0 ? null : MessagingJson.MAPPER.readTree(bytes);
    }
}
