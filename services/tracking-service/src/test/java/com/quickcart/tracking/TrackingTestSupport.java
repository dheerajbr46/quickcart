package com.quickcart.tracking;

import java.time.Instant;
import java.util.UUID;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.kafka.KafkaContainer;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.Topics;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.tracking.notify.NotificationSender;
import com.redis.testcontainers.RedisContainer;

/** Kafka + Redis shared by the tracking ITs (static: the second instance in TwoInstancesIT needs the addresses). */
@TestConfiguration(proxyBeanMethods = false)
class TrackingTestSupport {

    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");
    static final RedisContainer REDIS = new RedisContainer("redis:7.4.12");

    static {
        KAFKA.start();
        REDIS.start();
    }

    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        // A consumer that dies mid-rebalance is only evicted after the session timeout (default 45s), stalling the
        // group's next assignment that long. 6s is the broker's minimum.
        registry.add("spring.kafka.consumer.properties.session.timeout.ms", () -> "6000");
        registry.add("spring.kafka.consumer.properties.heartbeat.interval.ms", () -> "2000");   // ≤ 1/3 of the session
    }

    static String[] instanceArgs() {
        return new String[] { "--server.port=0", "--spring.kafka.bootstrap-servers=" + KAFKA.getBootstrapServers(),
                "--spring.data.redis.host=" + REDIS.getHost(), "--spring.data.redis.port=" + REDIS.getFirstMappedPort(),
                "--spring.kafka.consumer.properties.session.timeout.ms=6000",
                "--spring.kafka.consumer.properties.heartbeat.interval.ms=2000" };
    }

    @Bean
    NewTopic orderEvents() {
        return new NewTopic(Topics.ORDER_EVENTS, 6, (short) 1);
    }

    @Bean
    NewTopic dispatchEvents() {
        return new NewTopic(Topics.DISPATCH_EVENTS, 6, (short) 1);
    }

    @Bean
    NewTopic riderLocations() {
        return new NewTopic(Topics.RIDER_LOCATIONS, 6, (short) 1);
    }

    @Bean
    @Primary
    RecordingNotifications recordingNotifications() {
        return new RecordingNotifications();
    }

    static final class RecordingNotifications implements NotificationSender {
        final java.util.List<String> sent = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public void send(String customerId, String orderId, String message) {
            sent.add(orderId + " " + customerId + " " + message);
        }

        long count(UUID orderId) {
            return sent.stream().filter(s -> s.startsWith(orderId.toString())).count();
        }
    }

    /** Publishes like the real producers: envelope JSON, key = aggregate id. */
    static void publish(KafkaTemplate<String, String> kafka, EnvelopeFactory envelopes, String topic, String key,
            Record payload) {
        String json = MessagingJson.MAPPER.writeValueAsString(envelopes.wrap(payload, key, UUID.randomUUID(), null));
        kafka.send(topic, key, json).join();
    }

    static Instant t(int seconds) {
        return Instant.parse("2026-12-05T10:00:00Z").plusSeconds(seconds);
    }
}
