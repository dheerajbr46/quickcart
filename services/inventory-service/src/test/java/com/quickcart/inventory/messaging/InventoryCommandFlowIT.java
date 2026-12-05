package com.quickcart.inventory.messaging;

import static com.quickcart.inventory.TestInfrastructure.KONDAPUR;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.kafka.KafkaContainer;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.LineItem;
import com.quickcart.contracts.ReserveStock;
import com.quickcart.contracts.StockReserved;
import com.quickcart.contracts.Topics;
import com.quickcart.inventory.TestInfrastructure;
import com.quickcart.messaging.MessagingJson;

/** The real path: command on Kafka → listener → outbox → relay → reply on Kafka, with ids carried through. */
@SpringBootTest
@Import(TestInfrastructure.class)
class InventoryCommandFlowIT {

    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    KafkaContainer kafkaContainer;

    @Test
    void reserveStockCommand_isAnsweredOnInventoryEvents() {
        UUID order = UUID.randomUUID();
        EventEnvelope command = envelopes.wrap(new ReserveStock(order, KONDAPUR, List.of(new LineItem("BEV-003", 1)), 300),
                order.toString(), order, null);

        kafka.send(Topics.INVENTORY_COMMANDS, order.toString(), MessagingJson.MAPPER.writeValueAsString(command));

        EventEnvelope reply = awaitReply(order, Duration.ofSeconds(60));
        assertThat(reply.eventType()).isEqualTo("StockReserved");
        assertThat(reply.correlationId()).isEqualTo(order);
        assertThat(reply.causationId()).isEqualTo(command.eventId());
        assertThat(((StockReserved) envelopes.payloadOf(reply)).orderId()).isEqualTo(order);
    }

    private EventEnvelope awaitReply(UUID order, Duration timeout) {
        Map<String, Object> config = Map.of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaContainer.getBootstrapServers());
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer())) {
            List<TopicPartition> partitions = new ArrayList<>();
            consumer.partitionsFor(Topics.INVENTORY_EVENTS).forEach(p -> partitions.add(new TopicPartition(p.topic(), p.partition())));
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                for (var record : consumer.poll(Duration.ofMillis(200))) {
                    if (order.toString().equals(record.key())) {
                        return MessagingJson.MAPPER.readValue(record.value(), EventEnvelope.class);
                    }
                }
            }
        }
        throw new AssertionError("No reply on " + Topics.INVENTORY_EVENTS + " for order " + order);
    }
}
