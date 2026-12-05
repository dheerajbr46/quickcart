package com.quickcart.dispatch;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.quickcart.contracts.Topics;
import com.redis.testcontainers.RedisContainer;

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
    @ServiceConnection
    RedisContainer redis() {
        return new RedisContainer("redis:7.4.12");
    }

    @Bean
    NewTopic dispatchCommandsTopic() {
        return new NewTopic(Topics.DISPATCH_COMMANDS, 6, (short) 1);
    }

    @Bean
    NewTopic dispatchEventsTopic() {
        return new NewTopic(Topics.DISPATCH_EVENTS, 6, (short) 1);
    }

    @Bean
    NewTopic riderLocationsTopic() {
        return new NewTopic(Topics.RIDER_LOCATIONS, 6, (short) 1);
    }
}
