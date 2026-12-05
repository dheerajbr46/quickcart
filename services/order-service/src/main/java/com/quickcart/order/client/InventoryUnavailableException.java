package com.quickcart.order.client;

/** Inventory could not answer (5xx, timeout, connection failure, circuit open). Retryable. */
public class InventoryUnavailableException extends RuntimeException {

    public InventoryUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
