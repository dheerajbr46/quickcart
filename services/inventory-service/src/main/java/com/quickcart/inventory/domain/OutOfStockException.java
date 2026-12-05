package com.quickcart.inventory.domain;

/** Thrown inside the reservation transaction so that every earlier increment rolls back with it. */
public class OutOfStockException extends RuntimeException {

    private final String sku;

    public OutOfStockException(String sku) {
        super("Out of stock: " + sku, null, false, false);
        this.sku = sku;
    }

    public String sku() {
        return sku;
    }
}
