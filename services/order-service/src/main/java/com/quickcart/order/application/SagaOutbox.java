package com.quickcart.order.application;

import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.quickcart.contracts.AssignRider;
import com.quickcart.contracts.AuthorizePayment;
import com.quickcart.contracts.CancelAssignment;
import com.quickcart.contracts.CapturePayment;
import com.quickcart.contracts.CommitStock;
import com.quickcart.contracts.ConfirmReservation;
import com.quickcart.contracts.OrderStatusChanged;
import com.quickcart.contracts.ReleaseStock;
import com.quickcart.contracts.ReserveStock;
import com.quickcart.contracts.Topics;
import com.quickcart.contracts.VoidPayment;
import com.quickcart.messaging.outbox.OutboxWriter;
import com.quickcart.order.domain.Order;
import com.quickcart.order.domain.Transition;
import com.quickcart.order.persistence.OrderRepository;

/**
 * Writes the effects of one transition inside the caller's transaction: the commands (keyed by
 * orderId, in order), and, if the status changed, a history row plus OrderStatusChanged.
 */
@Component
public class SagaOutbox {

    private final OutboxWriter outbox;
    private final OrderRepository orders;

    SagaOutbox(OutboxWriter outbox, OrderRepository orders) {
        this.outbox = outbox;
        this.orders = orders;
    }

    /** {@code causationId} is the eventId of the reply that caused this, or null for placement and timeouts. */
    public void write(Order order, Transition transition, UUID causationId, Instant at) {
        String key = order.id().toString();
        UUID correlationId = order.id();
        for (Record command : transition.commands()) {
            outbox.append(topicFor(command), key, command, correlationId, causationId);
        }
        if (transition.statusChanged()) {
            String from = transition.from() == null ? null : transition.from().name();
            orders.appendHistory(order.id(), transition.from(), transition.to(), transition.reason(), at);
            outbox.append(Topics.ORDER_EVENTS, key, new OrderStatusChanged(order.id(), order.customerId(), from,
                    transition.to().name(), transition.reason(), at), correlationId, causationId);
        }
    }

    static String topicFor(Record command) {
        return switch (command) {
            case ReserveStock c -> Topics.INVENTORY_COMMANDS;
            case ConfirmReservation c -> Topics.INVENTORY_COMMANDS;
            case ReleaseStock c -> Topics.INVENTORY_COMMANDS;
            case CommitStock c -> Topics.INVENTORY_COMMANDS;
            case AuthorizePayment c -> Topics.PAYMENT_COMMANDS;
            case VoidPayment c -> Topics.PAYMENT_COMMANDS;
            case CapturePayment c -> Topics.PAYMENT_COMMANDS;
            case AssignRider c -> Topics.DISPATCH_COMMANDS;
            case CancelAssignment c -> Topics.DISPATCH_COMMANDS;
            default -> throw new IllegalArgumentException("Not a saga command: " + command.getClass().getName());
        };
    }
}
