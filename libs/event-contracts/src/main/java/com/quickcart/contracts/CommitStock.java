package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Command on inventory.commands: at pickup, deduct the reserved stock from on-hand. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CommitStock(
        UUID orderId) {
}
