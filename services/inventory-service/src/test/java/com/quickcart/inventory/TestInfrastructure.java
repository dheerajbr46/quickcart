package com.quickcart.inventory;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.redis.testcontainers.RedisContainer;

/** Real Postgres, Kafka and Redis at the compose versions, shared by every IT through the context cache. */
@TestConfiguration(proxyBeanMethods = false)
public class TestInfrastructure {

    public static final java.util.UUID GACHIBOWLI = java.util.UUID.fromString("01954a5e-0000-7000-8000-000000000001");
    public static final java.util.UUID MADHAPUR = java.util.UUID.fromString("01954a5e-0000-7000-8000-000000000002");
    public static final java.util.UUID KONDAPUR = java.util.UUID.fromString("01954a5e-0000-7000-8000-000000000003");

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
    @ServiceConnection
    RedisContainer redis() {
        return new RedisContainer("redis:7.4.12");
    }

    @Bean
    org.apache.kafka.clients.admin.NewTopic inventoryCommands() {
        return new org.apache.kafka.clients.admin.NewTopic(com.quickcart.contracts.Topics.INVENTORY_COMMANDS, 6, (short) 1);
    }

    @Bean
    org.apache.kafka.clients.admin.NewTopic inventoryEvents() {
        return new org.apache.kafka.clients.admin.NewTopic(com.quickcart.contracts.Topics.INVENTORY_EVENTS, 6, (short) 1);
    }

    @Bean
    org.apache.kafka.clients.admin.NewTopic inventoryCommandsDlt() {
        return new org.apache.kafka.clients.admin.NewTopic(
                com.quickcart.contracts.Topics.deadLetter(com.quickcart.contracts.Topics.INVENTORY_COMMANDS), 1, (short) 1);
    }
}
