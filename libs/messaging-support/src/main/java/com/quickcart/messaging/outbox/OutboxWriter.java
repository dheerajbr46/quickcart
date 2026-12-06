package com.quickcart.messaging.outbox;

import java.util.Map;
import java.util.UUID;
import java.util.function.IntConsumer;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.messaging.MessagingJson;

/**
 * Records a message in the outbox as part of the caller's transaction, so the state change and the
 * intent to publish commit or roll back together.
 */
public class OutboxWriter {

    private static final String INSERT = """
            insert into outbox (id, topic, message_key, bucket, event_type, payload, headers)
            values (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
            """;

    private final JdbcTemplate jdbc;
    private final EnvelopeFactory envelopes;
    private final int buckets;
    private final IntConsumer onCommit;

    public OutboxWriter(JdbcTemplate jdbc, EnvelopeFactory envelopes, int buckets) {
        this(jdbc, envelopes, buckets, bucket -> { });
    }

    /**
     * @param onCommit told the bucket of every row after the transaction that wrote it commits (never on
     *                 rollback), so the relay can publish it at once instead of at its next poll (ADR-0019)
     */
    public OutboxWriter(JdbcTemplate jdbc, EnvelopeFactory envelopes, int buckets, IntConsumer onCommit) {
        this.jdbc = jdbc;
        this.envelopes = envelopes;
        this.buckets = buckets;
        this.onCommit = onCommit;
    }

    /**
     * Same contract as {@code @Transactional(propagation = MANDATORY)}, checked explicitly so it
     * holds without relying on this bean being proxied.
     *
     * @param key the Kafka message key and envelope aggregateId: orderId for order topics
     * @return the envelope written, whose eventId the caller can use as a causationId
     */
    public EventEnvelope append(String topic, String key, Record payload, UUID correlationId, UUID causationId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "OutboxWriter.append must run inside the transaction that makes the state change");
        }
        EventEnvelope envelope = envelopes.wrap(payload, key, correlationId, causationId);
        Map<String, String> trace = TracePropagation.capture();
        int bucket = bucketOf(key, buckets);
        jdbc.update(INSERT,
                envelope.eventId(),
                topic,
                key,
                bucket,
                envelope.eventType(),
                MessagingJson.MAPPER.writeValueAsString(envelope),
                trace.isEmpty() ? null : MessagingJson.MAPPER.writeValueAsString(trace));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    onCommit.accept(bucket);
                }
            });
        }
        return envelope;
    }

    /** String.hashCode is fixed by the Java spec, so a key maps to the same bucket on every JVM. */
    static int bucketOf(String key, int buckets) {
        return Math.floorMod(key.hashCode(), buckets);
    }
}
