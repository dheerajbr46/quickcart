package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.UUID;

/** Event on order.events: the public status feed. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrderStatusChanged(
        UUID orderId,
        String customerId,
        String fromStatus,
        String toStatus,
        String reason,
        Instant at) {
}
