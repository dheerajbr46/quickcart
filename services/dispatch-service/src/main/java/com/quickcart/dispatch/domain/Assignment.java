package com.quickcart.dispatch.domain;

import java.time.Instant;
import java.util.UUID;

import com.quickcart.contracts.GeoPoint;

public record Assignment(UUID id, UUID orderId, UUID storeId, GeoPoint pickup, GeoPoint dropoff, AssignmentStatus status,
        UUID riderId, int attempts, Instant offerExpiresAt, Instant searchDeadline) {
}
