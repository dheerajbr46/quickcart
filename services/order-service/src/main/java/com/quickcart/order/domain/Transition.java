package com.quickcart.order.domain;

import java.util.List;

/**
 * {@code from} is null only for placement (nothing → PENDING).
 * The result of applying one reply or timeout: the commands to send (in order) and what happened
 * to the status. The orchestrator persists the order, writes the commands to the outbox and, when
 * {@link #statusChanged()}, records history and publishes OrderStatusChanged.
 */
public record Transition(OrderStatus from, OrderStatus to, List<Record> commands, ReplyOutcome outcome, String reason) {

    public Transition {
        commands = List.copyOf(commands);
    }

    public boolean statusChanged() {
        return from != to;
    }
}
