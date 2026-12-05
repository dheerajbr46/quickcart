package com.quickcart.dispatch.messaging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.quickcart.contracts.AssignRider;
import com.quickcart.contracts.CancelAssignment;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.RiderLocationUpdated;
import com.quickcart.contracts.Topics;
import com.quickcart.dispatch.application.DispatchService;

@Component
class DispatchListeners {

    private static final Logger log = LoggerFactory.getLogger(DispatchListeners.class);

    private final EnvelopeFactory envelopes;
    private final DispatchService dispatch;

    DispatchListeners(EnvelopeFactory envelopes, DispatchService dispatch) {
        this.envelopes = envelopes;
        this.dispatch = dispatch;
    }

    @KafkaListener(topics = Topics.DISPATCH_COMMANDS)
    void onCommand(EventEnvelope envelope) {
        switch (envelopes.payloadOf(envelope)) {
            case AssignRider command -> dispatch.assign(envelope, command);
            case CancelAssignment command -> dispatch.cancel(envelope, command);
            default -> log.warn("Ignoring {} on {}", envelope.eventType(), Topics.DISPATCH_COMMANDS);
        }
    }

    /**
     * Positions overwrite the previous one, so replaying a ping is harmless: this consumer is
     * idempotent by nature and skips the processed_events table (2 writes per ping per rider would
     * be the hottest table in the system for no benefit). Keyed by riderId, so pings stay in order.
     */
    @KafkaListener(topics = Topics.RIDER_LOCATIONS, id = "rider-locations", idIsGroup = false)   // group stays dispatch-service (B29)
    void onLocation(EventEnvelope envelope) {
        if (envelopes.payloadOf(envelope) instanceof RiderLocationUpdated ping) {
            dispatch.recordLocation(ping.riderId(), new GeoPoint(ping.lat(), ping.lng()), ping.at());
        }
    }
}
