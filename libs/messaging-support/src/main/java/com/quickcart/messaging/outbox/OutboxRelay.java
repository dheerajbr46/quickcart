package com.quickcart.messaging.outbox;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.quickcart.messaging.MessagingJson;
import com.quickcart.messaging.MessagingProperties;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.context.Scope;
import tools.jackson.core.type.TypeReference;

/**
 * Publishes outbox rows to Kafka. Rows are split into buckets by message key; a relay works on a
 * bucket only while holding a transaction-scoped advisory lock on it, so any number of relays can
 * run while each key is published by one relay at a time, in seq order (ADR-0007).
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    /** First half of the two-int advisory lock key; the second half is the bucket. */
    static final int ADVISORY_LOCK_NAMESPACE = 0x0B0C_5EED;

    private static final String SELECT_BATCH = """
            select id, topic, message_key, event_type, payload::text as payload, headers::text as headers
            from outbox
            where published_at is null and bucket = ?
            order by seq
            limit ?
            """;

    private static final TypeReference<Map<String, String>> HEADERS = new TypeReference<>() {
    };

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final KafkaTemplate<String, String> kafka;
    private final int buckets;
    private final int batchSize;
    private final long sendTimeoutMillis;
    private final Counter published;

    public OutboxRelay(JdbcTemplate jdbc, TransactionTemplate transactions, KafkaTemplate<String, String> kafka,
            MessagingProperties properties, MeterRegistry meterRegistry) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.kafka = kafka;
        this.buckets = properties.outbox().buckets();
        this.batchSize = properties.relay().batchSize();
        this.sendTimeoutMillis = properties.relay().sendTimeout().toMillis();
        this.published = Counter.builder("quickcart.outbox.published")
                .description("Outbox rows published to Kafka")
                .register(meterRegistry);
    }

    /**
     * One pass over every bucket, starting at a random one so concurrent relays spread out.
     *
     * @return rows published in this pass
     */
    public int publishPending() {
        int total = 0;
        int start = ThreadLocalRandom.current().nextInt(buckets);
        for (int i = 0; i < buckets && !Thread.currentThread().isInterrupted(); i++) {
            total += publishBucket((start + i) % buckets);
        }
        return total;
    }

    int publishBucket(int bucket) {
        Integer sent = transactions.execute(status -> {
            Boolean locked = jdbc.queryForObject("select pg_try_advisory_xact_lock(?, ?)", Boolean.class,
                    ADVISORY_LOCK_NAMESPACE, bucket);
            if (!Boolean.TRUE.equals(locked)) {
                return 0;   // another relay owns this bucket right now
            }
            List<UUID> done = new ArrayList<>();
            for (Row row : jdbc.query(SELECT_BATCH, OutboxRelay::toRow, bucket, batchSize)) {
                if (!send(row)) {
                    break;  // keep per-key order: nothing after a failed row is sent in this pass
                }
                done.add(row.id());
            }
            if (!done.isEmpty()) {
                jdbc.update("update outbox set published_at = now() where id = any(?)",
                        ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", done.toArray())));
            }
            return done.size();
        });
        int count = sent == null ? 0 : sent;
        published.increment(count);
        return count;
    }

    private boolean send(Row row) {
        ProducerRecord<String, String> record = new ProducerRecord<>(row.topic(), null, row.key(), row.payload());
        record.headers().add("eventType", row.eventType().getBytes(StandardCharsets.UTF_8));
        row.trace().forEach((name, value) -> record.headers().add(name, value.getBytes(StandardCharsets.UTF_8)));
        // Making the stored context current lets the OpenTelemetry agent's Kafka instrumentation
        // create the producer span as a child of the original request's trace.
        try (Scope ignored = TracePropagation.restore(row.trace()).makeCurrent()) {
            kafka.send(record).get(sendTimeoutMillis, TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.warn("Outbox publish failed for event {} ({} to {}); will retry on a later pass",
                    row.id(), row.eventType(), row.topic(), e);
            return false;
        }
    }

    private static Row toRow(ResultSet rs, int rowNum) throws SQLException {
        String headers = rs.getString("headers");
        return new Row(
                rs.getObject("id", UUID.class),
                rs.getString("topic"),
                rs.getString("message_key"),
                rs.getString("event_type"),
                rs.getString("payload"),
                headers == null ? Map.of() : MessagingJson.MAPPER.readValue(headers, HEADERS));
    }

    private record Row(UUID id, String topic, String key, String eventType, String payload, Map<String, String> trace) {
    }
}
