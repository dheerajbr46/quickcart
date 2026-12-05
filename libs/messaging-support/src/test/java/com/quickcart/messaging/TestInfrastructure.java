package com.quickcart.messaging;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Real Postgres and Kafka at the versions used in infra/docker-compose.yml, shared via the context cache. */
@TestConfiguration(proxyBeanMethods = false)
public class TestInfrastructure {

    public static final String OUTBOX_TOPIC = "it.outbox";
    public static final String TRACE_TOPIC = "it.trace";
    public static final String LISTENER_TOPIC = "it.listener";

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer("postgres:16.16");
    }

    @Bean
    @ServiceConnection
    KafkaContainer kafka() {
        return new KafkaContainer("apache/kafka:4.4.0");
    }

    @Bean
    NewTopic outboxTopic() {
        return new NewTopic(OUTBOX_TOPIC, 6, (short) 1);
    }

    @Bean
    NewTopic traceTopic() {
        return new NewTopic(TRACE_TOPIC, 1, (short) 1);
    }

    @Bean
    NewTopic listenerTopic() {
        return new NewTopic(LISTENER_TOPIC, 6, (short) 1);
    }

    /** One partition, like the real DLTs, while the source topic has six. */
    @Bean
    NewTopic listenerDeadLetterTopic() {
        return new NewTopic(LISTENER_TOPIC + ".DLT", 1, (short) 1);
    }

    /** Reads a whole topic from the beginning until {@code done} accepts what has been read, or the timeout passes. */
    public static List<ConsumerRecord<String, byte[]>> readTopic(KafkaContainer kafka, String topic,
            Predicate<List<ConsumerRecord<String, byte[]>>> done, Duration timeout) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        try (KafkaConsumer<String, byte[]> consumer =
                new KafkaConsumer<>(config, new StringDeserializer(), new ByteArrayDeserializer())) {
            List<TopicPartition> partitions = consumer.partitionsFor(topic).stream()
                    .map(info -> new TopicPartition(topic, info.partition()))
                    .toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            List<ConsumerRecord<String, byte[]>> records = new ArrayList<>();
            long deadline = System.nanoTime() + timeout.toNanos();
            while (!done.test(records) && System.nanoTime() < deadline) {
                consumer.poll(Duration.ofMillis(200)).forEach(records::add);
            }
            return records;
        }
    }
}
