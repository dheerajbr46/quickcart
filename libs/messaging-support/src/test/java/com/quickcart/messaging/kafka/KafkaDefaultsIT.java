package com.quickcart.messaging.kafka;

import static com.quickcart.messaging.TestInfrastructure.LISTENER_TOPIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.testcontainers.kafka.KafkaContainer;

import com.quickcart.contracts.CommitStock;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.ReleaseStock;
import com.quickcart.contracts.UnknownEventTypeException;
import com.quickcart.messaging.Ids;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.messaging.TestInfrastructure;

@SpringBootTest
@Import(TestInfrastructure.class)
class KafkaDefaultsIT {

    private static final String DLT = LISTENER_TOPIC + ".DLT";
    private static final Duration WAIT = Duration.ofSeconds(30);

    @Autowired
    KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    RecordingListener listener;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    KafkaContainer kafka;
    @Autowired
    DataSource dataSource;

    @Autowired
    org.springframework.kafka.core.ConsumerFactory<?, ?> consumerFactory;

    @Test
    void consumers_startFromEarliest_soANewGroupNeverSkipsMessagesPublishedBeforeItJoined() {
        assertThat(consumerFactory.getConfigurationProperties())
                .containsEntry(org.apache.kafka.clients.consumer.ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
                .containsEntry(org.apache.kafka.clients.consumer.ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed")
                .containsEntry(org.apache.kafka.clients.consumer.ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
    }

    @Test
    void redeliveredEvent_isAppliedOnce_withIdsInMdc() {
        UUID order = UUID.randomUUID();
        EventEnvelope envelope = envelopes.wrap(new CommitStock(order), order.toString(), order, null);
        String json = MessagingJson.MAPPER.writeValueAsString(envelope);

        kafkaTemplate.send(LISTENER_TOPIC, order.toString(), json);
        kafkaTemplate.send(LISTENER_TOPIC, order.toString(), json);

        await().atMost(WAIT).untilAsserted(() -> assertThat(listener.deliveries(envelope.eventId())).isEqualTo(2));
        assertThat(listener.applied(envelope.eventId())).isEqualTo(1);
        assertThat(listener.correlationInMdc(envelope.eventId())).isEqualTo(order.toString());
    }

    @Test
    void undeserializableRecord_fromAnyPartition_goesStraightToTheSinglePartitionDlt() {
        String marker = "not an envelope " + UUID.randomUUID();

        kafkaTemplate.send(LISTENER_TOPIC, 5, "poison", marker);   // the DLT has no partition 5

        ConsumerRecord<String, byte[]> dead = awaitDeadLetter(marker);
        assertThat(dead.partition()).isZero();
        assertThat(header(dead, "kafka_dlt-exception-fqcn")).isEqualTo(DeserializationException.class.getName());
        assertThat(header(dead, "kafka_dlt-original-partition")).isNotNull();
    }

    @Test
    void unknownEventType_isNotRetried() {
        UUID order = UUID.randomUUID();
        EventEnvelope envelope = new EventEnvelope(Ids.newId(), "NoSuchEvent", 1, Instant.now(), order.toString(),
                order, null, MessagingJson.MAPPER.createObjectNode());

        kafkaTemplate.send(LISTENER_TOPIC, order.toString(), MessagingJson.MAPPER.writeValueAsString(envelope));

        ConsumerRecord<String, byte[]> dead = awaitDeadLetter(envelope.eventId().toString());
        assertThat(header(dead, "kafka_dlt-exception-cause-fqcn")).isEqualTo(UnknownEventTypeException.class.getName());
        assertThat(listener.deliveries(envelope.eventId())).isOne();
    }

    @Test
    void failingHandler_isRetriedThreeTimes_thenDeadLettered_withNoDedupeRowLeft() {
        UUID order = UUID.randomUUID();
        EventEnvelope envelope = envelopes.wrap(new ReleaseStock(order, RecordingListener.ALWAYS_FAIL),
                order.toString(), order, null);

        kafkaTemplate.send(LISTENER_TOPIC, order.toString(), MessagingJson.MAPPER.writeValueAsString(envelope));

        awaitDeadLetter(envelope.eventId().toString());
        assertThat(listener.deliveries(envelope.eventId())).isEqualTo(3);
        assertThat(listener.applied(envelope.eventId())).isZero();
        assertThat(new JdbcTemplate(dataSource).queryForObject(
                "select count(*) from processed_events where event_id = ?", Integer.class, envelope.eventId())).isZero();
    }

    private ConsumerRecord<String, byte[]> awaitDeadLetter(String marker) {
        List<ConsumerRecord<String, byte[]>> records = TestInfrastructure.readTopic(kafka, DLT,
                read -> read.stream().anyMatch(r -> contains(r, marker)), WAIT);
        return records.stream().filter(r -> contains(r, marker)).findFirst()
                .orElseThrow(() -> new AssertionError("No DLT record containing " + marker));
    }

    private static boolean contains(ConsumerRecord<String, byte[]> record, String marker) {
        return record.value() != null && new String(record.value(), StandardCharsets.UTF_8).contains(marker);
    }

    private static String header(ConsumerRecord<String, byte[]> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
