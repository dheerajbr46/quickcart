package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Command on payment.commands: authorize the order total. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AuthorizePayment(
        UUID orderId,
        String customerId,
        long amountMinor,
        String currency,
        String paymentMethodToken,
        UUID storeId,
        long itemsSubtotalMinor,
        long deliveryFeeMinor) {
}
