package com.quickcart.messaging.outbox;

import static org.awaitility.Awaitility.await;

import com.quickcart.messaging.MessagingProperties;

import com.quickcart.contracts.EnvelopeFactory;

import java.util.concurrent.CopyOnWriteArrayList;

import static com.quickcart.messaging.TestInfrastructure.TRACE_TOPIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;

import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.ReleaseStock;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.messaging.TestInfrastructure;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;

@SpringBootTest
@Import(TestInfrastructure.class)
class OutboxIT {

    @Autowired
    OutboxWriter writer;
    @Autowired
    OutboxRelay relay;
    @Autowired
    OutboxMaintenance maintenance;
    @Autowired
    PlatformTransactionManager transactionManager;
    @Autowired
    DataSource dataSource;
    @Autowired
    KafkaContainer kafka;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    MessagingProperties properties;

    JdbcTemplate jdbc;
    TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(transactionManager);
    }

    @Test
    void append_outsideTransaction_isRejected() {
        UUID order = UUID.randomUUID();

        assertThatThrownBy(() -> writer.append(TRACE_TOPIC, order.toString(), new ReleaseStock(order, "x"), order, null))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void append_inRolledBackTransaction_leavesNoRow() {
        UUID order = UUID.randomUUID();
        AtomicReference<EventEnvelope> written = new AtomicReference<>();

        tx.executeWithoutResult(status -> {
            written.set(writer.append(TRACE_TOPIC, order.toString(), new ReleaseStock(order, "x"), order, null));
            status.setRollbackOnly();
        });

        assertThat(countRows(written.get().eventId())).isZero();
    }

    @Test
    void append_storesTheEnvelopeWithItsBucket() {
        UUID order = UUID.randomUUID();
        UUID cause = UUID.randomUUID();

        EventEnvelope envelope = tx.execute(status ->
                writer.append(TRACE_TOPIC, order.toString(), new ReleaseStock(order, "x"), order, cause));

        Map<String, Object> row = jdbc.queryForMap(
                "select topic, message_key, bucket, event_type, payload::text as payload, headers, published_at from outbox where id = ?",
                envelope.eventId());
        assertThat(row).containsEntry("topic", TRACE_TOPIC)
                .containsEntry("message_key", order.toString())
                .containsEntry("event_type", "ReleaseStock")
                .containsEntry("headers", null)        // no active span, so no trace context
                .containsEntry("published_at", null);
        assertThat(((Number) row.get("bucket")).intValue()).isEqualTo(OutboxWriter.bucketOf(order.toString(), 8));
        assertThat(MessagingJson.MAPPER.readValue((String) row.get("payload"), EventEnvelope.class)).isEqualTo(envelope);
    }

    @Test
    void relay_publishesWithTheTraceContextCapturedAtWriteTime() {
        UUID order = UUID.randomUUID();
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        String spanId = "00f067aa0ba902b7";
        Span requestSpan = Span.wrap(SpanContext.create(traceId, spanId, TraceFlags.getSampled(), TraceState.getDefault()));

        EventEnvelope envelope;
        try (Scope ignored = requestSpan.storeInContext(Context.root()).makeCurrent()) {
            envelope = tx.execute(status ->
                    writer.append(TRACE_TOPIC, order.toString(), new ReleaseStock(order, "x"), order, null));
        }
        relay.publishPending();

        List<ConsumerRecord<String, byte[]>> records = TestInfrastructure.readTopic(kafka, TRACE_TOPIC,
                read -> read.stream().anyMatch(r -> eventId(r).equals(envelope.eventId())), Duration.ofSeconds(30));
        ConsumerRecord<String, byte[]> record = records.stream()
                .filter(r -> eventId(r).equals(envelope.eventId())).findFirst().orElseThrow();
        assertThat(record.key()).isEqualTo(order.toString());
        assertThat(header(record, "traceparent")).isEqualTo("00-" + traceId + "-" + spanId + "-01");
        assertThat(header(record, "eventType")).isEqualTo("ReleaseStock");
        assertThat(jdbc.queryForObject("select published_at is not null from outbox where id = ?", Boolean.class,
                envelope.eventId())).isTrue();
    }

    @Test
    void append_tellsTheBucketAfterCommit_andNothingOnRollback() {
        List<Integer> told = new CopyOnWriteArrayList<>();
        OutboxWriter notifying = new OutboxWriter(jdbc, envelopes, 8, told::add);
        UUID committed = UUID.randomUUID();
        UUID rolledBack = UUID.randomUUID();

        tx.executeWithoutResult(status -> {
            notifying.append(TRACE_TOPIC, committed.toString(), new ReleaseStock(committed, "x"), committed, null);
            assertThat(told).as("not before the commit").isEmpty();
        });
        tx.executeWithoutResult(status -> {
            notifying.append(TRACE_TOPIC, rolledBack.toString(), new ReleaseStock(rolledBack, "x"), rolledBack, null);
            status.setRollbackOnly();
        });

        assertThat(told).containsExactly(OutboxWriter.bucketOf(committed.toString(), 8));
    }

    @Test
    void wakeOnCommit_publishesWithoutWaitingForThePoll() {
        // Interval of an hour: after the scheduler's first pass, only a wake-up can publish the row in time.
        MessagingProperties hourly = new MessagingProperties(properties.outbox(),
                new MessagingProperties.Relay(true, Duration.ofHours(1), 200, Duration.ofSeconds(10), 1, true),
                properties.cleanup());
        OutboxScheduler scheduler = new OutboxScheduler(relay, maintenance, hourly);
        OutboxWriter waking = new OutboxWriter(jdbc, envelopes, 8, scheduler::wakeUp);
        UUID order = UUID.randomUUID();
        scheduler.start();
        try {
            await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject(
                    "select count(*) from outbox where published_at is null", Integer.class) == 0);
            EventEnvelope envelope = tx.execute(status ->
                    waking.append(TRACE_TOPIC, order.toString(), new ReleaseStock(order, "x"), order, null));

            await().atMost(Duration.ofSeconds(3)).until(() -> jdbc.queryForObject(
                    "select published_at is not null from outbox where id = ?", Boolean.class, envelope.eventId()));
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void maintenance_deletesOnlyRowsPastRetention() {
        UUID oldRow = UUID.randomUUID();
        UUID newRow = UUID.randomUUID();
        insertPublished(oldRow, "now() - interval '4 days'");
        insertPublished(newRow, "now()");
        UUID oldEvent = UUID.randomUUID();
        UUID newEvent = UUID.randomUUID();
        jdbc.update("insert into processed_events (event_id, processed_at) values (?, now() - interval '15 days')", oldEvent);
        jdbc.update("insert into processed_events (event_id) values (?)", newEvent);

        maintenance.deletePublishedOlderThan(Duration.ofDays(3));
        maintenance.deleteProcessedEventsOlderThan(Duration.ofDays(14));

        assertThat(countRows(oldRow)).isZero();
        assertThat(countRows(newRow)).isOne();
        assertThat(jdbc.queryForObject("select count(*) from processed_events where event_id in (?, ?)", Integer.class,
                oldEvent, newEvent)).isOne();
    }

    @Test
    void lag_reportsTheAgeOfTheOldestUnpublishedRow() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into outbox (id, topic, message_key, bucket, event_type, payload, created_at)
                values (?, 'it.unused', 'k', 0, 'ReleaseStock', '{}'::jsonb, now() - interval '90 seconds')
                """, id);
        try {
            assertThat(maintenance.lagSeconds()).isGreaterThanOrEqualTo(90);
        } finally {
            jdbc.update("update outbox set published_at = now() where id = ?", id);   // keep it away from the relay
        }
    }

    private void insertPublished(UUID id, String publishedAt) {
        jdbc.update("insert into outbox (id, topic, message_key, bucket, event_type, payload, published_at) "
                + "values (?, 'it.unused', 'k', 0, 'ReleaseStock', '{}'::jsonb, " + publishedAt + ")", id);
    }

    private int countRows(UUID id) {
        return jdbc.queryForObject("select count(*) from outbox where id = ?", Integer.class, id);
    }

    private static UUID eventId(ConsumerRecord<String, byte[]> record) {
        return MessagingJson.MAPPER.readValue(record.value(), EventEnvelope.class).eventId();
    }

    private static String header(ConsumerRecord<String, byte[]> record, String name) {
        return new String(record.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }
}
