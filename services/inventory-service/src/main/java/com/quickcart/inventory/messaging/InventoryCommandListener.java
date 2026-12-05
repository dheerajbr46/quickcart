package com.quickcart.inventory.messaging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.quickcart.contracts.CommitStock;
import com.quickcart.contracts.ConfirmReservation;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.ReleaseStock;
import com.quickcart.contracts.ReserveStock;
import com.quickcart.contracts.Topics;
import com.quickcart.inventory.application.ReservationService;

/** Thin: decode, dispatch. Retries, dead-lettering and MDC come from messaging-support. */
@Component
class InventoryCommandListener {

    private static final Logger log = LoggerFactory.getLogger(InventoryCommandListener.class);

    private final EnvelopeFactory envelopes;
    private final ReservationService reservations;

    InventoryCommandListener(EnvelopeFactory envelopes, ReservationService reservations) {
        this.envelopes = envelopes;
        this.reservations = reservations;
    }

    @KafkaListener(topics = Topics.INVENTORY_COMMANDS)
    void on(EventEnvelope envelope) {
        switch (envelopes.payloadOf(envelope)) {
            case ReserveStock command -> reservations.reserve(envelope, command);
            case ConfirmReservation command -> reservations.confirm(envelope, command);
            case ReleaseStock command -> reservations.release(envelope, command);
            case CommitStock command -> reservations.commit(envelope, command);
            default -> log.warn("Ignoring {} on {}", envelope.eventType(), Topics.INVENTORY_COMMANDS);
        }
    }
}
