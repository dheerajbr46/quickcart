package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Command on payment.commands: compensation; a no-op if not authorized. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record VoidPayment(
        UUID orderId,
        String reason) {
}
