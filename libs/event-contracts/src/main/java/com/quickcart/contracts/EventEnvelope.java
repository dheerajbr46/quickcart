package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

/** Wrapper for every Kafka message value. {@code eventId} is the consumer idempotency key, {@code aggregateId} is the message key and {@code causationId} may be null. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record EventEnvelope(
        UUID eventId,
        String eventType,
        int version,
        Instant occurredAt,
        String aggregateId,
        UUID correlationId,
        UUID causationId,
        JsonNode payload) {
}
