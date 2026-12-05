package com.quickcart.inventory.domain;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.quickcart.contracts.LineItem;

/**
 * Validated, merged and SKU-sorted line items. Every transaction locks stock rows in SKU order,
 * so two orders for the same SKUs can never wait on each other in a cycle (no deadlocks).
 */
public final class ReservationLines {

    public static final int MAX_LINES = 20;
    public static final int MAX_QUANTITY = 10;

    private ReservationLines() {
    }

    public static List<LineItem> normalize(List<LineItem> items) {
        if (items == null || items.isEmpty()) {
            throw new InvalidReservationException("no line items");
        }
        Map<String, Integer> bySku = new TreeMap<>();
        for (LineItem item : items) {
            if (item == null || item.sku() == null || item.sku().isBlank() || item.quantity() <= 0) {
                throw new InvalidReservationException("invalid line item " + item);
            }
            bySku.merge(item.sku(), item.quantity(), Integer::sum);
        }
        if (bySku.size() > MAX_LINES || bySku.values().stream().anyMatch(quantity -> quantity > MAX_QUANTITY)) {
            throw new InvalidReservationException("at most " + MAX_LINES + " SKUs and " + MAX_QUANTITY + " units each");
        }
        return bySku.entrySet().stream().map(entry -> new LineItem(entry.getKey(), entry.getValue())).toList();
    }
}
