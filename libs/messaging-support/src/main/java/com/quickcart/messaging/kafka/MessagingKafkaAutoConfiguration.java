package com.quickcart.messaging.kafka;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaConsumerFactoryCustomizer;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RecordInterceptor;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.UnknownEventTypeException;
import com.quickcart.messaging.Ids;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.messaging.MessagingProperties;

import tools.jackson.core.JacksonException;

/**
 * Kafka defaults for every QuickCart service. Rather than replacing Boot's factories it customizes
 * them, so connection details (including Testcontainers' {@code @ServiceConnection}) keep working.
 */
@AutoConfiguration(afterName = "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration")
@ConditionalOnClass(KafkaTemplate.class)
@EnableConfigurationProperties(MessagingProperties.class)
public class MessagingKafkaAutoConfiguration {

    /** Three delivery attempts in total, then the dead-letter topic. */
    static final int RETRIES = 2;

    @Bean
    @ConditionalOnMissingBean
    EnvelopeFactory envelopeFactory() {
        return new EnvelopeFactory(MessagingJson.MAPPER, Clock.systemUTC(), Ids::newId);
    }

    @Bean
    DefaultKafkaProducerFactoryCustomizer quickcartProducerDefaults() {
        return factory -> factory.updateConfigs(Map.of(
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true));
    }

    @Bean
    DefaultKafkaConsumerFactoryCustomizer quickcartConsumerDefaults(Environment environment) {
        return factory -> {
            Map<String, Object> config = new HashMap<>();
            config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);   // the container commits after the listener returns
            config.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
            config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
            config.put(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, EnvelopeDeserializer.class);
            // Kafka's default, "latest", makes a new consumer group skip whatever was published
            // before it got its partitions: on a first deploy that silently loses commands.
            if (!factory.getConfigurationProperties().containsKey(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG)) {
                config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
            }
            // Kafka's default session timeout (45s) leaves a crashed consumer's partitions idle for that long, longer
            // than the saga's step timeouts: orders were cancelled although the reply had been sent (chaos C5, ADR-0017).
            // 10s bounds the failover gap; heartbeats every 3s (≤ 1/3 of it, B31) come from a background thread, so
            // slow listeners do not cause spurious rebalances (max.poll.interval.ms covers those).
            if (!factory.getConfigurationProperties().containsKey(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG)) {
                config.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 10_000);
                config.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, 3_000);
            }
            if (!factory.getConfigurationProperties().containsKey(ConsumerConfig.GROUP_ID_CONFIG)) {
                config.put(ConsumerConfig.GROUP_ID_CONFIG, environment.getRequiredProperty("spring.application.name"));
            }
            factory.updateConfigs(config);
        };
    }

    @Bean
    DeadLetterPublisher deadLetterPublisher(ProducerFactory<?, ?> producerFactory) {
        return new DeadLetterPublisher(producerFactory.getConfigurationProperties());
    }

    @Bean
    @ConditionalOnMissingBean(CommonErrorHandler.class)
    DefaultErrorHandler quickcartErrorHandler(DeadLetterPublisher deadLetterPublisher,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistry) {
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(RETRIES);
        backOff.setInitialInterval(200);
        backOff.setMultiplier(2.0);
        backOff.setMaxInterval(2_000);
        var meters = meterRegistry.getIfAvailable(() -> io.micrometer.core.instrument.Metrics.globalRegistry);
        // Counted so a dead letter can be alerted on (any increase is an incident); inspected and replayed via /admin/dlt.
        DefaultErrorHandler handler = new DefaultErrorHandler((record, exception) -> {
            meters.counter("quickcart.dlt.published", "topic", record.topic()).increment();
            deadLetterPublisher.recoverer().accept(record, exception);
        }, backOff);
        // Deserialization failures are already non-retryable by default. These cannot succeed on retry either.
        handler.addNotRetryableExceptions(UnknownEventTypeException.class, JacksonException.class);
        return handler;
    }

    @Bean
    @ConditionalOnMissingBean(RecordInterceptor.class)
    RecordInterceptor<Object, Object> mdcRecordInterceptor() {
        return new MdcRecordInterceptor();
    }
}
