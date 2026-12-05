package com.quickcart.tracking.messaging;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.quickcart.contracts.AssignmentCancelled;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.OrderDelivered;
import com.quickcart.contracts.OrderStatusChanged;
import com.quickcart.contracts.RiderAssigned;
import com.quickcart.contracts.RiderLocationUpdated;
import com.quickcart.contracts.Topics;
import com.quickcart.tracking.application.TrackingService;

/**
 * Group {@code tracking-service}: instances split the partitions, and Redis pub/sub brings each update to whichever
 * instance holds the customer's stream. Idempotent without a processed_events table (no database): see TrackStore.
 */
@Component
class TrackingListeners {

    private final EnvelopeFactory envelopes;
    private final TrackingService tracking;

    TrackingListeners(EnvelopeFactory envelopes, TrackingService tracking) {
        this.envelopes = envelopes;
        this.tracking = tracking;
    }

    @KafkaListener(topics = Topics.ORDER_EVENTS, id = "tracking-orders", idIsGroup = false)
    void onOrderEvent(EventEnvelope envelope) {
        if (envelopes.payloadOf(envelope) instanceof OrderStatusChanged event) {
            tracking.onStatus(event);
        }
    }

    @KafkaListener(topics = Topics.DISPATCH_EVENTS, id = "tracking-dispatch", idIsGroup = false)
    void onDispatchEvent(EventEnvelope envelope) {
        switch (envelopes.payloadOf(envelope)) {
            case RiderAssigned event -> tracking.onRiderAssigned(event);
            case OrderDelivered event -> tracking.onRiderReleased(event.orderId(), event.riderId());
            case AssignmentCancelled event -> tracking.onRiderReleased(event.orderId(), event.riderId());
            default -> {
                // pickup and failures reach the customer as order statuses (order.events)
            }
        }
    }

    @KafkaListener(topics = Topics.RIDER_LOCATIONS, id = "tracking-locations", idIsGroup = false)
    void onLocation(EventEnvelope envelope) {
        if (envelopes.payloadOf(envelope) instanceof RiderLocationUpdated ping) {
            tracking.onLocation(ping);
        }
    }
}
