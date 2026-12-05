package com.quickcart.messaging.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.Topics;
import com.quickcart.messaging.MessagingJson;

class MdcRecordInterceptorTest {

    private final MdcRecordInterceptor interceptor = new MdcRecordInterceptor();
    private final UUID eventId = UUID.randomUUID();
    private final UUID correlationId = UUID.randomUUID();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void orderTopic_putsOrderIdAndIdsIntoMdc_thenClearsThem() {
        ConsumerRecord<Object, Object> record = record(Topics.INVENTORY_EVENTS, "order-1");

        interceptor.intercept(record, null);

        assertThat(MDC.get("orderId")).isEqualTo("order-1");
        assertThat(MDC.get("correlationId")).isEqualTo(correlationId.toString());
        assertThat(MDC.get("eventId")).isEqualTo(eventId.toString());
        assertThat(MDC.get("eventType")).isEqualTo("StockReserved");

        interceptor.afterRecord(record, null);

        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
    }

    @Test
    void riderLocations_useRiderId() {
        interceptor.intercept(record(Topics.RIDER_LOCATIONS, "rider-7"), null);

        assertThat(MDC.get("riderId")).isEqualTo("rider-7");
        assertThat(MDC.get("orderId")).isNull();
    }

    private ConsumerRecord<Object, Object> record(String topic, String aggregateId) {
        EventEnvelope envelope = new EventEnvelope(eventId, "StockReserved", 1, Instant.now(), aggregateId,
                correlationId, null, MessagingJson.MAPPER.createObjectNode());
        return new ConsumerRecord<>(topic, 0, 0, aggregateId, envelope);
    }
}
