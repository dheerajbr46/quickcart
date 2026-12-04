package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Command on inventory.commands: remove the expiry and hold until pickup. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ConfirmReservation(
        UUID orderId) {
}
