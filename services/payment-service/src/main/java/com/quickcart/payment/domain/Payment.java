package com.quickcart.payment.domain;

import java.util.UUID;

public record Payment(
        UUID id,
        UUID orderId,
        String customerId,
        UUID storeId,
        long amountMinor,
        long itemsSubtotalMinor,
        long deliveryFeeMinor,
        String currency,
        PaymentStatus status,
        String pspReference,
        String failureReason,
        UUID correlationId) {

    /** Idempotency keys sent to the PSP: stable per payment and operation, so retries are safe. */
    public String pspKey(PspOperation operation) {
        return id + ":" + operation.name();
    }

    /** Recovers the payment id from a PSP idempotency key, or null if it is not one of ours. */
    public static UUID paymentIdFromKey(String key) {
        if (key == null || key.indexOf(':') != 36) {
            return null;
        }
        try {
            return UUID.fromString(key.substring(0, 36));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
