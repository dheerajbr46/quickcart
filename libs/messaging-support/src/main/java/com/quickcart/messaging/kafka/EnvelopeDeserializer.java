package com.quickcart.messaging.kafka;

import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.serialization.Deserializer;

import com.quickcart.contracts.EventEnvelope;
import com.quickcart.messaging.MessagingJson;

/**
 * Reads the envelope and rejects one missing the fields every consumer relies on. Wrapped in
 * ErrorHandlingDeserializer, a failure here sends the record straight to the dead-letter topic.
 */
public class EnvelopeDeserializer implements Deserializer<EventEnvelope> {

    @Override
    public EventEnvelope deserialize(String topic, byte[] data) {
        if (data == null) {
            return null;
        }
        EventEnvelope envelope = MessagingJson.MAPPER.readValue(data, EventEnvelope.class);
        if (envelope.eventId() == null || envelope.eventType() == null || envelope.payload() == null
                || envelope.aggregateId() == null) {
            throw new SerializationException("Envelope on " + topic + " lacks eventId, eventType, aggregateId or payload");
        }
        return envelope;
    }
}
