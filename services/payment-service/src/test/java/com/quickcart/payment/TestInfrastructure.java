package com.quickcart.payment;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.quickcart.contracts.Topics;

@TestConfiguration(proxyBeanMethods = false)
public class TestInfrastructure {

    public static final String WEBHOOK_SECRET = "test-secret";

    /** The PSP, stubbed. Templating gives each payment a deterministic reference: psp_<idempotency key>. */
    public static final WireMockServer PSP = start();

    private static WireMockServer start() {
        WireMockServer server = new WireMockServer(options().dynamicPort().templatingEnabled(true).globalTemplating(true));
        server.start();
        return server;
    }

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
    NewTopic paymentCommandsTopic() {
        return new NewTopic(Topics.PAYMENT_COMMANDS, 6, (short) 1);
    }

    @Bean
    NewTopic paymentEventsTopic() {
        return new NewTopic(Topics.PAYMENT_EVENTS, 6, (short) 1);
    }
}
