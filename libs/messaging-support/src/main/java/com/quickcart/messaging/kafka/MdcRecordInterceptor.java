package com.quickcart.messaging.kafka;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.MDC;
import org.springframework.kafka.listener.RecordInterceptor;

import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.Topics;

/** Puts the envelope's ids into the logging MDC for the duration of one record. */
public class MdcRecordInterceptor implements RecordInterceptor<Object, Object> {

    static final String EVENT_ID = "eventId";
    static final String EVENT_TYPE = "eventType";
    static final String CORRELATION_ID = "correlationId";
    static final String ORDER_ID = "orderId";
    static final String RIDER_ID = "riderId";

    @Override
    public ConsumerRecord<Object, Object> intercept(ConsumerRecord<Object, Object> record, Consumer<Object, Object> consumer) {
        if (record.value() instanceof EventEnvelope envelope) {
            MDC.put(EVENT_ID, envelope.eventId().toString());
            MDC.put(EVENT_TYPE, envelope.eventType());
            if (envelope.correlationId() != null) {
                MDC.put(CORRELATION_ID, envelope.correlationId().toString());
            }
            MDC.put(Topics.RIDER_LOCATIONS.equals(record.topic()) ? RIDER_ID : ORDER_ID, envelope.aggregateId());
        }
        return record;
    }

    @Override
    public void afterRecord(ConsumerRecord<Object, Object> record, Consumer<Object, Object> consumer) {
        clear();
    }

    @Override
    public void clearThreadState(Consumer<?, ?> consumer) {
        clear();
    }

    private static void clear() {
        MDC.remove(EVENT_ID);
        MDC.remove(EVENT_TYPE);
        MDC.remove(CORRELATION_ID);
        MDC.remove(ORDER_ID);
        MDC.remove(RIDER_ID);
    }
}
