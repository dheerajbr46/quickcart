package com.quickcart.order.domain;

import com.quickcart.contracts.LineItem;

/** A line as ordered, with the unit price quoted at placement (prices are frozen per order). */
public record PricedItem(String sku, int quantity, long unitPriceMinor) {

    public LineItem toLineItem() {
        return new LineItem(sku, quantity);
    }
}
