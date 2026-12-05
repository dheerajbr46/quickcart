package com.quickcart.messaging.kafka;

import org.apache.kafka.common.serialization.Serializer;

import com.quickcart.contracts.EventEnvelope;
import com.quickcart.messaging.MessagingJson;

public class EnvelopeSerializer implements Serializer<EventEnvelope> {

    @Override
    public byte[] serialize(String topic, EventEnvelope envelope) {
        return envelope == null ? null : MessagingJson.MAPPER.writeValueAsBytes(envelope);
    }
}
