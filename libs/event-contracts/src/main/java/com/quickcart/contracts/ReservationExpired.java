package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Event on inventory.events: emitted by the expiry job. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReservationExpired(
        UUID orderId) {
}
