package com.quickcart.messaging.outbox;

import java.time.Clock;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.messaging.MessagingProperties;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;

/**
 * Outbox and idempotent consumer, for services with a database. The transaction manager is
 * whatever the service uses (JDBC or JPA); both expose the same JDBC connection to JdbcTemplate,
 * so outbox rows join the business transaction.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration",
        "com.quickcart.messaging.kafka.MessagingKafkaAutoConfiguration" })
@ConditionalOnClass({ JdbcTemplate.class, KafkaTemplate.class })
@ConditionalOnBean({ DataSource.class, ProducerFactory.class })
public class MessagingOutboxAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    OutboxWriter outboxWriter(DataSource dataSource, EnvelopeFactory envelopeFactory, MessagingProperties properties,
            ObjectProvider<OutboxScheduler> scheduler) {
        OutboxScheduler relayScheduler = properties.relay().wakeOnCommit() ? scheduler.getIfAvailable() : null;
        return new OutboxWriter(new JdbcTemplate(dataSource), envelopeFactory, properties.outbox().buckets(),
                relayScheduler == null ? bucket -> { } : relayScheduler::wakeUp);
    }

    @Bean
    @ConditionalOnMissingBean
    IdempotentHandler idempotentHandler(DataSource dataSource, PlatformTransactionManager transactionManager) {
        return new IdempotentHandler(new JdbcTemplate(dataSource), new TransactionTemplate(transactionManager));
    }

    @Bean
    OutboxProducer outboxProducer(ProducerFactory<?, ?> producerFactory) {
        return new OutboxProducer(producerFactory.getConfigurationProperties());
    }

    @Bean
    @ConditionalOnMissingBean
    OutboxRelay outboxRelay(DataSource dataSource, PlatformTransactionManager transactionManager,
            OutboxProducer outboxProducer, MessagingProperties properties, ObjectProvider<MeterRegistry> meterRegistry) {
        return new OutboxRelay(new JdbcTemplate(dataSource), new TransactionTemplate(transactionManager),
                outboxProducer.template(), properties, meterRegistry.getIfAvailable(() -> Metrics.globalRegistry));
    }

    @Bean
    @ConditionalOnMissingBean
    OutboxMaintenance outboxMaintenance(DataSource dataSource, MessagingProperties properties,
            ObjectProvider<MeterRegistry> meterRegistry) {
        OutboxMaintenance maintenance = new OutboxMaintenance(new JdbcTemplate(dataSource), Clock.systemUTC(),
                properties.cleanup().batchSize());
        Gauge.builder("quickcart.outbox.lag", maintenance::lagSeconds)
                .description("Age of the oldest unpublished outbox row")
                .baseUnit("seconds")
                .register(meterRegistry.getIfAvailable(() -> Metrics.globalRegistry));
        return maintenance;
    }

    @Bean
    @ConditionalOnBooleanProperty(name = "quickcart.messaging.relay.enabled", matchIfMissing = true)
    OutboxScheduler outboxScheduler(OutboxRelay relay, OutboxMaintenance maintenance, MessagingProperties properties) {
        return new OutboxScheduler(relay, maintenance, properties);
    }
}
