package com.quickcart.contracts;

import static com.quickcart.contracts.Samples.AT;
import static com.quickcart.contracts.Samples.ORDER;
import static com.quickcart.contracts.Samples.OTHER;
import static com.quickcart.contracts.Samples.STORE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class EnvelopeJsonTest {

    private static final UUID EVENT_ID = UUID.fromString("00000000-0000-7000-8000-0000000000ee");

    /** Strict on unknown fields, to prove tolerance comes from the contracts and not mapper settings. */
    private final JsonMapper mapper = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private final EnvelopeFactory factory =
            new EnvelopeFactory(mapper, Clock.fixed(AT, ZoneOffset.UTC), () -> EVENT_ID);

    static Stream<Record> samples() {
        return Samples.all();
    }

    @ParameterizedTest
    @MethodSource("samples")
    void everyRegisteredType_roundTripsThroughJson(Record payload) {
        EventEnvelope sent = factory.wrap(payload, ORDER.toString(), ORDER, OTHER);

        EventEnvelope received = mapper.readValue(mapper.writeValueAsString(sent), EventEnvelope.class);

        assertThat(received).usingRecursiveComparison().ignoringFields("payload").isEqualTo(sent);
        assertThat(factory.payloadOf(received)).isEqualTo(payload);
    }

    @ParameterizedTest
    @MethodSource("samples")
    void unknownFields_areIgnoredInEnvelopeAndPayload(Record payload) {
        ObjectNode json = mapper.valueToTree(factory.wrap(payload, ORDER.toString(), ORDER, null));
        json.put("addedInALaterVersion", "x");
        ((ObjectNode) json.get("payload")).put("addedInALaterVersion", "x");

        EventEnvelope received = mapper.readValue(json.toString(), EventEnvelope.class);

        assertThat(factory.payloadOf(received)).isEqualTo(payload);
    }

    @Test
    void unknownFields_areIgnoredInNestedValues() {
        LineItem item = mapper.readValue("{\"sku\":\"A\",\"quantity\":1,\"extra\":true}", LineItem.class);
        GeoPoint point = mapper.readValue("{\"lat\":1.0,\"lng\":2.0,\"extra\":true}", GeoPoint.class);

        assertThat(item).isEqualTo(new LineItem("A", 1));
        assertThat(point).isEqualTo(new GeoPoint(1.0, 2.0));
    }

    @Test
    void wrap_fillsEnvelopeMetadata() {
        EventEnvelope envelope = factory.wrap(new CommitStock(ORDER), ORDER.toString(), ORDER, null);

        assertThat(envelope.eventId()).isEqualTo(EVENT_ID);
        assertThat(envelope.eventType()).isEqualTo("CommitStock");
        assertThat(envelope.version()).isEqualTo(1);
        assertThat(envelope.occurredAt()).isEqualTo(AT);
        assertThat(envelope.aggregateId()).isEqualTo(ORDER.toString());
        assertThat(envelope.correlationId()).isEqualTo(ORDER);
        assertThat(envelope.causationId()).isNull();
        assertThat(mapper.writeValueAsString(envelope)).contains("\"occurredAt\":\"2026-12-04T10:15:30.123456Z\"");
    }

    @Test
    void wrap_rejectsUnregisteredPayload() {
        assertThatThrownBy(() -> factory.wrap(new LineItem("A", 1), "k", ORDER, null))
                .isInstanceOf(UnknownEventTypeException.class);
    }

    @Test
    void payloadOf_rejectsUnknownEventType() {
        EventEnvelope envelope = new EventEnvelope(EVENT_ID, "Nope", 1, AT, "k", ORDER, null, mapper.createObjectNode());

        assertThatThrownBy(() -> factory.payloadOf(envelope)).isInstanceOf(UnknownEventTypeException.class);
    }

    /** A field added to an existing message must therefore be a nullable type, never a primitive. */
    @Test
    void missingPrimitiveField_isRejected() {
        String json = "{\"orderId\":\"" + ORDER + "\",\"riderId\":\"" + OTHER + "\"}";

        assertThatThrownBy(() -> mapper.readValue(json, RiderAssigned.class))
                .isInstanceOf(MismatchedInputException.class);
    }

    @Test
    void missingListField_becomesEmptyList() {
        String json = "{\"orderId\":\"" + ORDER + "\",\"reason\":\"STORE_CLOSED\"}";

        StockReservationFailed event = mapper.readValue(json, StockReservationFailed.class);

        assertThat(event.unavailableSkus()).isEmpty();
    }

    @Test
    void listFields_areCopiedAndUnmodifiable() {
        List<LineItem> items = new ArrayList<>(List.of(new LineItem("A", 1)));
        ReserveStock command = new ReserveStock(ORDER, STORE, items, 300);

        items.clear();

        assertThat(command.items()).hasSize(1);
        assertThatThrownBy(() -> command.items().clear()).isInstanceOf(UnsupportedOperationException.class);
    }
}
