package com.quickcart.messaging.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import org.apache.kafka.common.errors.SerializationException;
import org.junit.jupiter.api.Test;

import com.quickcart.contracts.CommitStock;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.messaging.MessagingJson;

import tools.jackson.core.JacksonException;

class EnvelopeSerdeTest {

    private static final UUID ORDER = UUID.fromString("00000000-0000-7000-8000-000000000001");

    private final EnvelopeFactory factory = new EnvelopeFactory(MessagingJson.MAPPER,
            Clock.fixed(Instant.parse("2026-12-04T10:00:00Z"), ZoneOffset.UTC), UUID::randomUUID);
    private final EnvelopeSerializer serializer = new EnvelopeSerializer();
    private final EnvelopeDeserializer deserializer = new EnvelopeDeserializer();

    @Test
    void envelope_roundTrips() {
        EventEnvelope envelope = factory.wrap(new CommitStock(ORDER), ORDER.toString(), ORDER, null);

        EventEnvelope read = deserializer.deserialize("t", serializer.serialize("t", envelope));

        assertThat(read).isEqualTo(envelope);
    }

    @Test
    void envelopeWithoutEventId_isRejected() {
        byte[] json = "{\"eventType\":\"CommitStock\",\"version\":1,\"aggregateId\":\"k\",\"payload\":{}}"
                .getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> deserializer.deserialize("t", json)).isInstanceOf(SerializationException.class);
    }

    @Test
    void malformedJson_isRejected() {
        assertThatThrownBy(() -> deserializer.deserialize("t", "not json".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(JacksonException.class);
    }

    @Test
    void nulls_passThrough() {
        assertThat(serializer.serialize("t", null)).isNull();
        assertThat(deserializer.deserialize("t", null)).isNull();
    }
}
