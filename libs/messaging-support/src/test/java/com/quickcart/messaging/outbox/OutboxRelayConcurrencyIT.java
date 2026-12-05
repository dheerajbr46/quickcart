package com.quickcart.messaging.outbox;

import static com.quickcart.messaging.TestInfrastructure.OUTBOX_TOPIC;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import javax.sql.DataSource;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.OrderStatusChanged;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.messaging.MessagingProperties;
import com.quickcart.messaging.TestInfrastructure;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The scenario from docs/services/libs.md: 1,000 rows across 50 keys written by concurrent threads
 * while two relays, each with its own Kafka producer, publish at the same time.
 */
@SpringBootTest
@Import(TestInfrastructure.class)
class OutboxRelayConcurrencyIT {

    private static final int WRITERS = 10;
    private static final int KEYS_PER_WRITER = 5;
    private static final int EVENTS_PER_KEY = 20;
    private static final int TOTAL = WRITERS * KEYS_PER_WRITER * EVENTS_PER_KEY;

    @Autowired
    OutboxWriter writer;
    @Autowired
    OutboxRelay relayA;
    @Autowired
    PlatformTransactionManager transactionManager;
    @Autowired
    DataSource dataSource;
    @Autowired
    ProducerFactory<?, ?> producerFactory;
    @Autowired
    MessagingProperties properties;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    KafkaContainer kafka;

    @Test
    void twoRelays_publishEveryRowExactlyOnce_inPerKeyOrder() throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        OutboxProducer secondProducer = new OutboxProducer(producerFactory.getConfigurationProperties());
        OutboxRelay relayB = new OutboxRelay(new JdbcTemplate(dataSource), new TransactionTemplate(transactionManager),
                secondProducer.template(), properties, new SimpleMeterRegistry());
        ExecutorService pool = Executors.newFixedThreadPool(WRITERS + 2);
        AtomicBoolean writing = new AtomicBoolean(true);
        try {
            // Each writer owns its keys, so writes for one key are serialized, as an aggregate's
            // optimistic lock guarantees in the services (see ADR-0007). Writers still run concurrently.
            List<Future<?>> writes = new ArrayList<>();
            for (int w = 0; w < WRITERS; w++) {
                List<UUID> keys = IntStream.range(0, KEYS_PER_WRITER).mapToObj(i -> UUID.randomUUID()).toList();
                writes.add(pool.submit(() -> {
                    for (int n = 0; n < EVENTS_PER_KEY; n++) {
                        String sequence = Integer.toString(n);
                        tx.executeWithoutResult(status -> keys.forEach(key -> writer.append(OUTBOX_TOPIC, key.toString(),
                                new OrderStatusChanged(key, "customer", null, sequence, null, Instant.now()), key, null)));
                    }
                }));
            }
            Future<Integer> publishedByA = pool.submit(relayLoop(relayA, writing, jdbc));
            Future<Integer> publishedByB = pool.submit(relayLoop(relayB, writing, jdbc));

            for (Future<?> write : writes) {
                write.get(2, TimeUnit.MINUTES);
            }
            writing.set(false);
            int a = publishedByA.get(2, TimeUnit.MINUTES);
            int b = publishedByB.get(2, TimeUnit.MINUTES);

            assertThat(a).as("relay A published").isPositive();
            assertThat(b).as("relay B published").isPositive();
            assertThat(jdbc.queryForObject("select count(*) from outbox where topic = ? and published_at is null",
                    Integer.class, OUTBOX_TOPIC)).isZero();
        } finally {
            pool.shutdownNow();
            secondProducer.destroy();
        }

        List<ConsumerRecord<String, byte[]>> records = TestInfrastructure.readTopic(kafka, OUTBOX_TOPIC,
                read -> read.size() >= TOTAL, Duration.ofSeconds(60));

        List<EventEnvelope> received = records.stream()
                .map(record -> MessagingJson.MAPPER.readValue(record.value(), EventEnvelope.class))
                .toList();
        assertThat(received).as("no row published twice").hasSize(TOTAL);
        assertThat(received.stream().map(EventEnvelope::eventId).distinct()).hasSize(TOTAL);

        // Records of one key share a partition, so arrival order within a key is publish order.
        Map<String, List<Integer>> sequenceByKey = received.stream().collect(Collectors.groupingBy(
                EventEnvelope::aggregateId, LinkedHashMap::new,
                Collectors.mapping(envelope -> Integer.parseInt(
                        ((OrderStatusChanged) envelopes.payloadOf(envelope)).toStatus()), Collectors.toList())));
        List<Integer> expected = IntStream.range(0, EVENTS_PER_KEY).boxed().toList();
        assertThat(sequenceByKey).hasSize(WRITERS * KEYS_PER_WRITER);
        assertThat(sequenceByKey).allSatisfy((key, sequence) -> assertThat(sequence).as("key %s", key).isEqualTo(expected));
    }

    /** Publishes until the writers are done and nothing is left. Returns the rows this relay published. */
    private static Callable<Integer> relayLoop(OutboxRelay relay, AtomicBoolean writing, JdbcTemplate jdbc) {
        return () -> {
            int published = 0;
            while (writing.get() || jdbc.queryForObject(
                    "select count(*) from outbox where topic = ? and published_at is null", Integer.class, OUTBOX_TOPIC) > 0) {
                published += relay.publishPending();
            }
            return published;
        };
    }
}
