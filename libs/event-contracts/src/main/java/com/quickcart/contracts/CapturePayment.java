package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Command on payment.commands: capture a previously authorized payment. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CapturePayment(
        UUID orderId) {
}
