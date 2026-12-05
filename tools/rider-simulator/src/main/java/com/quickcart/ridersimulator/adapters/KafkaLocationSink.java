package com.quickcart.ridersimulator.adapters;

import java.time.Instant;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.RiderLocationUpdated;
import com.quickcart.contracts.Topics;
import com.quickcart.ridersimulator.sim.LocationSink;

import com.quickcart.ridersimulator.config.WireJson;

/**
 * Publishes straight to Kafka. The outbox rule is for services whose state change must not be lost or
 * diverge from the event; a GPS ping has no state behind it, and the next one supersedes a lost one.
 * Key = riderId, so one rider's pings stay ordered on one partition.
 */
@Component
class KafkaLocationSink implements LocationSink {

    private static final Logger log = LoggerFactory.getLogger(KafkaLocationSink.class);

    private final KafkaTemplate<String, String> kafka;
    private final EnvelopeFactory envelopes;

    KafkaLocationSink(KafkaTemplate<String, String> kafka, EnvelopeFactory envelopes) {
        this.kafka = kafka;
        this.envelopes = envelopes;
    }

    @Override
    public void publish(UUID riderId, GeoPoint at, Instant when, UUID activeOrderId) {
        String key = riderId.toString();
        EventEnvelope envelope = envelopes.wrap(new RiderLocationUpdated(riderId, at.lat(), at.lng(), when, activeOrderId),
                key, riderId, null);
        kafka.send(Topics.RIDER_LOCATIONS, key, WireJson.MAPPER.writeValueAsString(envelope)).whenComplete((result, error) -> {
            if (error != null) {
                log.warn("Location ping for rider {} not sent: {}", riderId, error.getMessage());
            }
        });
    }
}
