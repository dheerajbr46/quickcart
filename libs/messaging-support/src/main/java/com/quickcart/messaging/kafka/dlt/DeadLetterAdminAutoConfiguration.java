package com.quickcart.messaging.kafka.dlt;

import java.util.Map;

import javax.sql.DataSource;

import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;

/**
 * Dead-letter admin (ADR-0011) for services that consume Kafka and have a database (the audit table comes with the
 * messaging migrations). The HTTP endpoints are added when the service is a servlet web app.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration",
        "com.quickcart.messaging.kafka.MessagingKafkaAutoConfiguration" })
@ConditionalOnClass({ JdbcTemplate.class, KafkaTemplate.class })
@ConditionalOnBean({ DataSource.class, ConsumerFactory.class, ProducerFactory.class })
@ConditionalOnBooleanProperty(name = "quickcart.messaging.dead-letter-admin.enabled", matchIfMissing = true)
public class DeadLetterAdminAutoConfiguration {

    @Bean
    DeadLetterAdmin deadLetterAdmin(ConsumerFactory<?, ?> consumerFactory, ProducerFactory<?, ?> producerFactory,
            DataSource dataSource, KafkaListenerEndpointRegistry listeners, ObjectProvider<MeterRegistry> meters,
            DeadLetterProducer producer) {
        return new DeadLetterAdmin(new DeadLetterReader(consumerFactory.getConfigurationProperties()), producer.template(),
                new JdbcTemplate(dataSource), listeners, meters.getIfAvailable(() -> Metrics.globalRegistry));
    }

    @Bean
    DeadLetterProducer deadLetterReplayProducer(ProducerFactory<?, ?> producerFactory) {
        return new DeadLetterProducer(producerFactory.getConfigurationProperties());
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass(name = "org.springframework.web.bind.annotation.RestController")
    DeadLetterController deadLetterController(DeadLetterAdmin admin) {
        return new DeadLetterController(admin);
    }

    /** Raw bytes out, exactly as they were dead-lettered. Owns its producer factory so it is closed on shutdown. */
    static class DeadLetterProducer implements org.springframework.beans.factory.DisposableBean {

        private final DefaultKafkaProducerFactory<String, byte[]> factory;
        private final KafkaTemplate<String, byte[]> template;

        DeadLetterProducer(Map<String, Object> config) {
            this.factory = new DefaultKafkaProducerFactory<>(config, new StringSerializer(), new ByteArraySerializer());
            this.template = new KafkaTemplate<>(factory);
        }

        KafkaTemplate<String, byte[]> template() {
            return template;
        }

        @Override
        public void destroy() {
            factory.destroy();
        }
    }
}
