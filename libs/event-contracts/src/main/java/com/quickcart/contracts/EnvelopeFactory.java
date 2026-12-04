package com.quickcart.contracts;

import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

import tools.jackson.databind.json.JsonMapper;

/**
 * Builds envelopes around registered payloads and reads payloads back out. The clock and id
 * generator are supplied by the caller, which keeps this library free of infrastructure.
 */
public final class EnvelopeFactory {

    private final JsonMapper mapper;
    private final Clock clock;
    private final Supplier<UUID> eventIds;

    public EnvelopeFactory(JsonMapper mapper, Clock clock, Supplier<UUID> eventIds) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.eventIds = Objects.requireNonNull(eventIds, "eventIds");
    }

    /**
     * @param aggregateId   orderId, or riderId for locations; used as the Kafka message key
     * @param correlationId ties together every message of one saga
     * @param causationId   eventId of the message that caused this one, or null
     */
    public EventEnvelope wrap(Record payload, String aggregateId, UUID correlationId, UUID causationId) {
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(aggregateId, "aggregateId");
        Objects.requireNonNull(correlationId, "correlationId");
        EventTypes.Registration type = EventTypes.byClass(payload.getClass());
        return new EventEnvelope(eventIds.get(), type.eventType(), type.version(), clock.instant(),
                aggregateId, correlationId, causationId, mapper.valueToTree(payload));
    }

    /** Deserializes the payload into the record registered for the envelope's {@code eventType}. */
    public Record payloadOf(EventEnvelope envelope) {
        EventTypes.Registration type = EventTypes.byType(envelope.eventType());
        return mapper.treeToValue(envelope.payload(), type.payloadClass());
    }
}
