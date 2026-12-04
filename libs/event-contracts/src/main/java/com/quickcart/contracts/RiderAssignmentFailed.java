package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Event on dispatch.events. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RiderAssignmentFailed(
        UUID orderId,
        String reason) {
}
