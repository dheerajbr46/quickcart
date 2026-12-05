package com.quickcart.order.client;

/** Inventory rejected our request (4xx we do not expect): a bug, so neither retried nor counted by the breaker. */
public class InventoryClientException extends RuntimeException {

    public InventoryClientException(String message) {
        super(message);
    }
}
