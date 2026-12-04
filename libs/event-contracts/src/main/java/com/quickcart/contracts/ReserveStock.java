package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.UUID;

/** Command on inventory.commands: hold stock for an order. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReserveStock(
        UUID orderId,
        UUID storeId,
        List<LineItem> items,
        int holdSeconds) {

    public ReserveStock {
        // A missing list arrives as null; normalise it so readers never see null.
        items = items == null ? List.of() : List.copyOf(items);
    }
}
