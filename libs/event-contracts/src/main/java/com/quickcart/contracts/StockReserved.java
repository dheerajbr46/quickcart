package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.UUID;

/** Event on inventory.events. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StockReserved(
        UUID orderId,
        UUID reservationId,
        Instant expiresAt) {
}
