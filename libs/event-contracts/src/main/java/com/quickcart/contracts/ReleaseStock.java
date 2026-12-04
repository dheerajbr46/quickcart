package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Command on inventory.commands: compensation; a no-op if nothing is held. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReleaseStock(
        UUID orderId,
        String reason) {
}
