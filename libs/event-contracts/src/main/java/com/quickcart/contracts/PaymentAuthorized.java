package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Event on payment.events. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PaymentAuthorized(
        UUID orderId,
        UUID paymentId,
        long amountMinor,
        String currency) {
}
