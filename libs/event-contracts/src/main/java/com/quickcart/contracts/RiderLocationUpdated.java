package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.UUID;

/** Event on rider.locations. {@code activeOrderId} is null when the rider is idle. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RiderLocationUpdated(
        UUID riderId,
        double lat,
        double lng,
        Instant at,
        UUID activeOrderId) {
}
