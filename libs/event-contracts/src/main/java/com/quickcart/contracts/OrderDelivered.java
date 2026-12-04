package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.UUID;

/** Event on dispatch.events. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrderDelivered(
        UUID orderId,
        UUID riderId,
        Instant at) {
}
