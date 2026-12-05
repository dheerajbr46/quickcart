package com.quickcart.inventory.domain;

import java.util.UUID;

public class StoreNotFoundException extends RuntimeException {

    public StoreNotFoundException(UUID storeId) {
        super("Store " + storeId + " not found");
    }
}
