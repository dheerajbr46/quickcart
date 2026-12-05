package com.quickcart.tracking;

import static com.quickcart.tracking.TrackingTestSupport.publish;
import static com.quickcart.tracking.TrackingTestSupport.t;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.OrderStatusChanged;
import com.quickcart.contracts.RiderAssigned;
import com.quickcart.contracts.Topics;
import com.quickcart.web.test.TestTokens;

/**
 * Instance A (this test's context) consumes Kafka; instance B (a second application context, same group, its
 * listeners stopped) only holds the customer's stream. B must still see every update: Redis pub/sub fan-out.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TrackingTestSupport.class)
class TwoInstancesIT {

    static final String CUSTOMER = "01954a5e-2000-7000-8000-000000000004";
    static ConfigurableApplicationContext instanceB;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TrackingTestSupport.properties(registry);
    }

    @BeforeAll
    static void startB() {
        instanceB = new SpringApplicationBuilder(TrackingServiceApplication.class).run(TrackingTestSupport.instanceArgs());
        instanceB.getBean(KafkaListenerEndpointRegistry.class).stop();   // B consumes nothing
    }

    @AfterAll
    static void stopB() {
        instanceB.close();
    }

    @Value("${local.server.port}")
    int portA;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    KafkaListenerEndpointRegistry listenersA;

    @Test
    void aClientOnTheInstanceThatDoesNotConsume_stillGetsEveryUpdate() throws Exception {
        int portB = Integer.parseInt(instanceB.getEnvironment().getProperty("local.server.port"));
        assertThat(portB).isNotEqualTo(portA);
        // B joined and left the group before A existed: publish only once A owns every partition (else the event
        // waits for a rebalance, see TrackingTestSupport's session timeout).
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(60)).until(() -> listenersA.getListenerContainers()
                .stream().allMatch(c -> c.getAssignedPartitions() != null && c.getAssignedPartitions().size() == 6));
        UUID order = UUID.randomUUID();
        publish(kafka, envelopes, Topics.ORDER_EVENTS, order.toString(), new OrderStatusChanged(order, CUSTOMER, null, "PENDING", "PLACED", t(0)));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(30)).until(() ->
                SseClientProbe.visible(portB, order, CUSTOMER));

        try (SseClient onB = SseClient.open(portB, "/orders/" + order + "/track", TestTokens.customer(CUSTOMER))) {
            assertThat(onB.next().name()).isEqualTo("snapshot");
            publish(kafka, envelopes, Topics.ORDER_EVENTS, order.toString(),
                    new OrderStatusChanged(order, CUSTOMER, "PENDING", "CONFIRMED", "PAYMENT_AUTHORIZED", t(1)));
            publish(kafka, envelopes, Topics.DISPATCH_EVENTS, order.toString(), new RiderAssigned(order, UUID.randomUUID(), 300));
            SseClient.Event first = onB.next();
            SseClient.Event second = onB.next();
            assertThat(java.util.List.of(first.name(), second.name())).containsExactlyInAnyOrder("status", "rider");
            publish(kafka, envelopes, Topics.ORDER_EVENTS, order.toString(),
                    new OrderStatusChanged(order, CUSTOMER, "CONFIRMED", "CANCELLED", "TEST", t(2)));
            assertThat(onB.next().data().get("status").asString()).isEqualTo("CANCELLED");
            assertThat(onB.next()).isEqualTo(SseClient.END);
        }
        assertThat(instanceB.getBean(KafkaListenerEndpointRegistry.class).getListenerContainers())
                .allSatisfy(container -> assertThat(container.isRunning()).isFalse());
    }

    /** B serves the snapshot from Redis as soon as A has written it. */
    static final class SseClientProbe {
        static boolean visible(int port, UUID order, String customer) throws Exception {
            try (SseClient probe = SseClient.open(port, "/orders/" + order + "/track", TestTokens.customer(customer))) {
                return probe.status == 200;
            }
        }
    }
}
