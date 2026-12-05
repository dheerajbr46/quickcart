package com.quickcart.tracking.store;

import java.time.Instant;
import java.util.UUID;

/** What tracking knows about one order, as stored in {@code track:{orderId}}. Fields are null until known. */
public record TrackView(UUID orderId, String customerId, String status, String reason, Instant statusAt,
        UUID riderId, Integer etaSeconds, Instant assignedAt, Double riderLat, Double riderLng, Instant locationAt,
        Instant updatedAt) {

    public boolean terminal() {
        return "DELIVERED".equals(status) || "CANCELLED".equals(status);
    }
}
