package com.quickcart.inventory.domain;

import java.util.UUID;

public class ProductNotStockedException extends RuntimeException {

    public ProductNotStockedException(UUID storeId, String sku) {
        super("SKU " + sku + " is not stocked at store " + storeId);
    }
}
