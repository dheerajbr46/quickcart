package com.quickcart.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RecordInterceptor;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.messaging.kafka.EnvelopeDeserializer;
import com.quickcart.messaging.kafka.MessagingKafkaAutoConfiguration;
import com.quickcart.messaging.outbox.IdempotentHandler;
import com.quickcart.messaging.outbox.MessagingOutboxAutoConfiguration;
import com.quickcart.messaging.outbox.OutboxRelay;
import com.quickcart.messaging.outbox.OutboxWriter;

/** No broker or database needed: these beans do not connect when created. */
class MessagingAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withPropertyValues("spring.application.name=tracking-service")
            .withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class,
                    MessagingKafkaAutoConfiguration.class, MessagingOutboxAutoConfiguration.class));

    @Test
    void serviceWithoutDatabase_getsKafkaDefaultsButNoOutbox() {
        runner.run(context -> {
            assertThat(context).hasNotFailed()
                    .hasSingleBean(EnvelopeFactory.class)
                    .hasSingleBean(DefaultErrorHandler.class)
                    .hasSingleBean(RecordInterceptor.class)
                    .doesNotHaveBean(OutboxWriter.class)
                    .doesNotHaveBean(OutboxRelay.class)
                    .doesNotHaveBean(IdempotentHandler.class);
        });
    }

    @Test
    void consumerDefaults_areApplied() {
        runner.run(context -> assertThat(context.getBean(ConsumerFactory.class).getConfigurationProperties())
                .containsEntry(ConsumerConfig.GROUP_ID_CONFIG, "tracking-service")
                .containsEntry(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
                .containsEntry(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed")
                .containsEntry(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class)
                .containsEntry(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, EnvelopeDeserializer.class)
                .containsEntry(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 10_000)
                .containsEntry(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, 3_000));
    }

    @Test
    void explicitSessionTimeout_isKept() {
        runner.withPropertyValues("spring.kafka.consumer.properties.session.timeout.ms=6000",
                        "spring.kafka.consumer.properties.heartbeat.interval.ms=2000")
                .run(context -> assertThat(context.getBean(ConsumerFactory.class).getConfigurationProperties())
                        .containsEntry(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, "6000")
                        .containsEntry(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, "2000"));
    }

    @Test
    void explicitGroupId_isKept() {
        runner.withPropertyValues("spring.kafka.consumer.group-id=custom")
                .run(context -> assertThat(context.getBean(ConsumerFactory.class).getConfigurationProperties())
                        .containsEntry(ConsumerConfig.GROUP_ID_CONFIG, "custom"));
    }

    @Test
    void producerDefaults_areApplied() {
        runner.run(context -> assertThat(context.getBean(ProducerFactory.class).getConfigurationProperties())
                .containsEntry(ProducerConfig.ACKS_CONFIG, "all")
                .containsEntry(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true));
    }

    @Test
    void invalidBucketCount_failsStartup() {
        runner.withPropertyValues("quickcart.messaging.outbox.buckets=0")
                .run(context -> assertThat(context).hasFailed());
    }
}
