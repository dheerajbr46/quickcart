package com.quickcart.order.domain;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.quickcart.contracts.LineItem;

/** Merges repeated SKUs and sorts by SKU, then enforces the per-order limits. */
public final class OrderLines {

    public static final int MAX_LINES = 20;
    public static final int MAX_QUANTITY = 10;

    private OrderLines() {
    }

    public static List<LineItem> normalize(List<LineItem> items) {
        Map<String, Integer> bySku = new TreeMap<>();
        for (LineItem item : items) {
            bySku.merge(item.sku().strip(), item.quantity(), Integer::sum);
        }
        if (bySku.isEmpty() || bySku.size() > MAX_LINES) {
            throw new InvalidOrderException("An order needs 1 to " + MAX_LINES + " distinct SKUs");
        }
        bySku.forEach((sku, quantity) -> {
            if (quantity < 1 || quantity > MAX_QUANTITY) {
                throw new InvalidOrderException("Quantity of " + sku + " must be 1 to " + MAX_QUANTITY);
            }
        });
        return bySku.entrySet().stream().map(e -> new LineItem(e.getKey(), e.getValue())).toList();
    }
}
