package com.quickcart.order;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.quickcart.contracts.Topics;

/** Real Postgres and Kafka at the compose versions, shared by every IT through the context cache. */
@TestConfiguration(proxyBeanMethods = false)
public class TestInfrastructure {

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
    NewTopic inventoryCommands() {
        return new NewTopic(Topics.INVENTORY_COMMANDS, 6, (short) 1);
    }

    @Bean
    NewTopic paymentCommands() {
        return new NewTopic(Topics.PAYMENT_COMMANDS, 6, (short) 1);
    }

    @Bean
    NewTopic dispatchCommands() {
        return new NewTopic(Topics.DISPATCH_COMMANDS, 6, (short) 1);
    }

    @Bean
    NewTopic inventoryEvents() {
        return new NewTopic(Topics.INVENTORY_EVENTS, 6, (short) 1);
    }

    @Bean
    NewTopic paymentEvents() {
        return new NewTopic(Topics.PAYMENT_EVENTS, 6, (short) 1);
    }

    @Bean
    NewTopic dispatchEvents() {
        return new NewTopic(Topics.DISPATCH_EVENTS, 6, (short) 1);
    }

    @Bean
    NewTopic orderEvents() {
        return new NewTopic(Topics.ORDER_EVENTS, 6, (short) 1);
    }
}
