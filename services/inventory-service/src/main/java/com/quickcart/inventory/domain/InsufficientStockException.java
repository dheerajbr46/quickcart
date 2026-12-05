package com.quickcart.inventory.domain;

/** A stock decrease would leave on-hand below what is already reserved. */
public class InsufficientStockException extends RuntimeException {

    public InsufficientStockException(String sku) {
        super("Cannot reduce on-hand stock of " + sku + " below the reserved quantity");
    }
}
