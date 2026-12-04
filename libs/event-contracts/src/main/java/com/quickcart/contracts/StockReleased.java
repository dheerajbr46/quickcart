package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Event on inventory.events. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StockReleased(
        UUID orderId,
        String reason) {
}
