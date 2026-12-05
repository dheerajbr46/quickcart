package com.quickcart.order.domain;

public enum OrderStatus {
    PENDING, STOCK_RESERVED, CONFIRMED, RIDER_ASSIGNED, PICKED_UP, DELIVERED, CANCELLING, CANCELLED;

    public boolean isTerminal() {
        return this == DELIVERED || this == CANCELLED;
    }
}
