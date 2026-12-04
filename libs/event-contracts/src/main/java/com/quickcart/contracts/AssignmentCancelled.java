package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Event on dispatch.events: acknowledges CancelAssignment. {@code riderId} may be null. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AssignmentCancelled(
        UUID orderId,
        UUID riderId) {
}
