package com.quickcart.order.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.quickcart.contracts.AssignRider;
import com.quickcart.contracts.AssignmentCancelled;
import com.quickcart.contracts.AuthorizePayment;
import com.quickcart.contracts.CancelAssignment;
import com.quickcart.contracts.CapturePayment;
import com.quickcart.contracts.CommitStock;
import com.quickcart.contracts.ConfirmReservation;
import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.LineItem;
import com.quickcart.contracts.OrderDelivered;
import com.quickcart.contracts.OrderPickedUp;
import com.quickcart.contracts.PaymentAuthorizationFailed;
import com.quickcart.contracts.PaymentAuthorized;
import com.quickcart.contracts.PaymentCaptured;
import com.quickcart.contracts.PaymentVoided;
import com.quickcart.contracts.ReleaseStock;
import com.quickcart.contracts.ReservationConfirmed;
import com.quickcart.contracts.ReservationExpired;
import com.quickcart.contracts.ReserveStock;
import com.quickcart.contracts.RiderAssigned;
import com.quickcart.contracts.RiderAssignmentFailed;
import com.quickcart.contracts.StockCommitted;
import com.quickcart.contracts.StockReleased;
import com.quickcart.contracts.StockReservationFailed;
import com.quickcart.contracts.StockReserved;
import com.quickcart.contracts.VoidPayment;

/**
 * The order aggregate and its saga state, as a pure state machine: {@link #apply} takes a reply,
 * changes state and returns the commands to send. No I/O, so every path is unit-testable.
 * Rules: docs/04-order-saga.md.
 */
public final class Order {

    private final UUID id;
    private final String customerId;
    private final UUID storeId;
    private final GeoPoint pickup;
    private final GeoPoint dropoff;
    private final List<LineItem> items;
    private final Money itemsSubtotal;
    private final Money deliveryFee;
    private final String paymentMethodToken;
    private final SagaTimeouts timeouts;

    private OrderStatus status;
    private SagaStep step;
    private Instant stepDeadline;
    private final EnumSet<Compensation> pendingCompensations;
    private UUID riderId;
    private String cancelReason;

    private Order(UUID id, String customerId, UUID storeId, GeoPoint pickup, GeoPoint dropoff, List<LineItem> items,
            Money itemsSubtotal, Money deliveryFee, String paymentMethodToken, SagaTimeouts timeouts, OrderStatus status,
            SagaStep step, Instant stepDeadline, Set<Compensation> pendingCompensations, UUID riderId, String cancelReason) {
        this.id = Objects.requireNonNull(id);
        this.customerId = Objects.requireNonNull(customerId);
        this.storeId = Objects.requireNonNull(storeId);
        this.pickup = Objects.requireNonNull(pickup);
        this.dropoff = Objects.requireNonNull(dropoff);
        this.items = List.copyOf(items);
        this.itemsSubtotal = Objects.requireNonNull(itemsSubtotal);
        this.deliveryFee = Objects.requireNonNull(deliveryFee);
        this.paymentMethodToken = Objects.requireNonNull(paymentMethodToken);
        this.timeouts = Objects.requireNonNull(timeouts);
        this.status = Objects.requireNonNull(status);
        this.step = Objects.requireNonNull(step);
        this.stepDeadline = stepDeadline;
        this.pendingCompensations = pendingCompensations.isEmpty() ? EnumSet.noneOf(Compensation.class)
                : EnumSet.copyOf(pendingCompensations);
        this.riderId = riderId;
        this.cancelReason = cancelReason;
    }

    /** A new order: PENDING, waiting for stock. The returned transition carries ReserveStock. */
    public static Placed place(UUID id, String customerId, UUID storeId, GeoPoint pickup, GeoPoint dropoff,
            List<LineItem> items, Money itemsSubtotal, Money deliveryFee, String paymentMethodToken,
            SagaTimeouts timeouts, Instant now) {
        if (items.isEmpty()) {
            throw new IllegalArgumentException("An order needs at least one item");
        }
        Order order = new Order(id, customerId, storeId, pickup, dropoff, items, itemsSubtotal, deliveryFee,
                paymentMethodToken, timeouts, OrderStatus.PENDING, SagaStep.RESERVE_STOCK,
                now.plus(timeouts.reserveStock()), Set.of(), null, null);
        ReserveStock reserve = new ReserveStock(id, storeId, order.items, timeouts.holdSeconds());
        return new Placed(order, new Transition(null, OrderStatus.PENDING, List.of(reserve), ReplyOutcome.APPLIED, "PLACED"));
    }

    /** Rebuilds an order from storage. */
    public static Order restore(UUID id, String customerId, UUID storeId, GeoPoint pickup, GeoPoint dropoff,
            List<LineItem> items, Money itemsSubtotal, Money deliveryFee, String paymentMethodToken, SagaTimeouts timeouts,
            OrderStatus status, SagaInstance saga, UUID riderId, String cancelReason) {
        return new Order(id, customerId, storeId, pickup, dropoff, items, itemsSubtotal, deliveryFee, paymentMethodToken,
                timeouts, status, saga.step(), saga.stepDeadline(), saga.pendingCompensations(), riderId, cancelReason);
    }

    public Transition apply(Record reply, Instant now) {
        return switch (reply) {
            // inventory.events
            case StockReserved e when status == OrderStatus.PENDING ->
                    advance(OrderStatus.STOCK_RESERVED, SagaStep.AUTHORIZE_PAYMENT, now, "STOCK_RESERVED", authorizePayment());
            case StockReserved e when status == OrderStatus.CANCELLED ->
                    late("LATE_STOCK_RESERVED", new ReleaseStock(id, "LATE_RESERVATION"));
            case StockReservationFailed e when status == OrderStatus.PENDING ->
                    cancelImmediately("STOCK_UNAVAILABLE");
            // Stock is already released by inventory, so only payment and the assignment are undone.
            // RIDER_ASSIGNED is included: the rider would pick up stock that no longer exists.
            // (In STOCK_RESERVED it is stale: ConfirmReservation will be answered with ReservationExpired.)
            case ReservationExpired e when status == OrderStatus.CONFIRMED || status == OrderStatus.RIDER_ASSIGNED ->
                    startCancelling("RESERVATION_EXPIRED", EnumSet.of(Compensation.CANCEL_ASSIGNMENT, Compensation.VOID_PAYMENT));
            case StockReleased e when status == OrderStatus.CANCELLING -> acknowledge(Compensation.RELEASE_STOCK);
            case ReservationConfirmed e -> ack();
            case StockCommitted e -> ack();
            case StockReleased e when status == OrderStatus.CANCELLED -> ack();

            // payment.events
            case PaymentAuthorized e when status == OrderStatus.STOCK_RESERVED ->
                    advance(OrderStatus.CONFIRMED, SagaStep.ASSIGN_RIDER, now, "PAYMENT_AUTHORIZED",
                            new ConfirmReservation(id), new AssignRider(id, storeId, pickup, dropoff));
            case PaymentAuthorized e when status == OrderStatus.CANCELLING || status == OrderStatus.CANCELLED ->
                    late("LATE_PAYMENT_AUTHORIZED", new VoidPayment(id, "LATE_AUTHORIZATION"));   // money must never be stuck
            case PaymentAuthorizationFailed e when status == OrderStatus.STOCK_RESERVED ->
                    startCancelling("PAYMENT_" + e.reason(), EnumSet.of(Compensation.VOID_PAYMENT, Compensation.RELEASE_STOCK));
            case PaymentVoided e when status == OrderStatus.CANCELLING -> acknowledge(Compensation.VOID_PAYMENT);
            case PaymentCaptured e -> ack();
            case PaymentVoided e when status == OrderStatus.CANCELLED -> ack();

            // dispatch.events
            case RiderAssigned e when status == OrderStatus.CONFIRMED -> {
                riderId = e.riderId();
                yield advance(OrderStatus.RIDER_ASSIGNED, SagaStep.AWAIT_PICKUP, now, "RIDER_ASSIGNED");
            }
            case RiderAssigned e when status == OrderStatus.CANCELLING || status == OrderStatus.CANCELLED ->
                    late("LATE_RIDER_ASSIGNED", new CancelAssignment(id, "LATE_ASSIGNMENT"));
            case RiderAssignmentFailed e when status == OrderStatus.CONFIRMED ->
                    startCancelling("NO_RIDER", EnumSet.allOf(Compensation.class));
            case OrderPickedUp e when status == OrderStatus.RIDER_ASSIGNED ->
                    advance(OrderStatus.PICKED_UP, SagaStep.AWAIT_DELIVERY, now, "PICKED_UP",
                            new CommitStock(id), new CapturePayment(id));
            // Pivot (ADR-0016, B39): the rider already has the goods, so the cancellation we started is abandoned and
            // the order goes forward. Only possible while the assignment cancel is unanswered: payment and stock
            // compensations are not sent until dispatch confirms the cancel.
            case OrderPickedUp e when status == OrderStatus.CANCELLING
                    && pendingCompensations.contains(Compensation.CANCEL_ASSIGNMENT) -> {
                riderId = e.riderId();
                cancelReason = null;
                pendingCompensations.clear();
                yield advance(OrderStatus.PICKED_UP, SagaStep.AWAIT_DELIVERY, now, "PICKED_UP_BEFORE_CANCEL",
                        new CommitStock(id), new CapturePayment(id));
            }
            case OrderDelivered e when status == OrderStatus.PICKED_UP ->
                    advance(OrderStatus.DELIVERED, SagaStep.DONE, now, "DELIVERED");
            case AssignmentCancelled e when status == OrderStatus.CANCELLING -> acknowledge(Compensation.CANCEL_ASSIGNMENT);
            case AssignmentCancelled e when status == OrderStatus.CANCELLED -> ack();

            // Not an error (saga rule 3): throwing would retry and dead-letter a harmless reply.
            default -> new Transition(status, status, List.of(), ReplyOutcome.STALE, "STALE_" + reply.getClass().getSimpleName());
        };
    }

    /** Called by the timeout scanner once the step deadline has passed. */
    public Transition onTimeout(Instant now) {
        if (stepDeadline == null || now.isBefore(stepDeadline)) {
            return new Transition(status, status, List.of(), ReplyOutcome.NOT_DUE, null);
        }
        return switch (status) {
            case PENDING -> cancelImmediately("STOCK_TIMEOUT");
            case STOCK_RESERVED -> startCancelling("PAYMENT_TIMEOUT",
                    EnumSet.of(Compensation.VOID_PAYMENT, Compensation.RELEASE_STOCK));
            case CONFIRMED -> startCancelling("RIDER_TIMEOUT", EnumSet.allOf(Compensation.class));
            case RIDER_ASSIGNED, PICKED_UP -> {
                stepDeadline = null;   // alert once; the order is never cancelled after a rider has it
                yield new Transition(status, status, List.of(), ReplyOutcome.ALERT,
                        status == OrderStatus.RIDER_ASSIGNED ? "PICKUP_OVERDUE" : "DELIVERY_OVERDUE");
            }
            default -> {
                stepDeadline = null;
                yield new Transition(status, status, List.of(), ReplyOutcome.NOT_DUE, null);
            }
        };
    }

    private Transition advance(OrderStatus to, SagaStep nextStep, Instant now, String reason, Record... commands) {
        OrderStatus from = status;
        status = to;
        step = nextStep;
        stepDeadline = deadline(nextStep, now);
        return new Transition(from, to, List.of(commands), ReplyOutcome.APPLIED, reason);
    }

    /** Nothing was reserved or charged yet: cancel at once, releasing stock defensively (step table). */
    private Transition cancelImmediately(String reason) {
        OrderStatus from = status;
        status = OrderStatus.CANCELLED;
        step = SagaStep.DONE;
        stepDeadline = null;
        cancelReason = reason;
        pendingCompensations.clear();
        return new Transition(from, status, List.of(new ReleaseStock(id, reason)), ReplyOutcome.APPLIED, reason);
    }

    private Transition startCancelling(String reason, EnumSet<Compensation> compensations) {
        OrderStatus from = status;
        status = OrderStatus.CANCELLING;
        step = SagaStep.COMPENSATING;
        stepDeadline = null;
        cancelReason = reason;
        pendingCompensations.clear();
        pendingCompensations.addAll(compensations);
        // The assignment goes first, alone (ADR-0016): a rider may have picked up already without us knowing yet
        // (events in flight). Voiding and releasing then would give away delivered goods; they wait for the cancel.
        List<Record> commands = pendingCompensations.contains(Compensation.CANCEL_ASSIGNMENT)
                ? List.of(new CancelAssignment(id, reason))
                : commandsFor(pendingCompensations, reason);
        return new Transition(from, status, commands, ReplyOutcome.APPLIED, reason);
    }

    private List<Record> commandsFor(Set<Compensation> compensations, String reason) {
        List<Record> commands = new ArrayList<>();
        for (Compensation compensation : Compensation.values()) {   // declaration order
            if (!compensations.contains(compensation)) {
                continue;
            }
            commands.add(switch (compensation) {
                case CANCEL_ASSIGNMENT -> new CancelAssignment(id, reason);
                case VOID_PAYMENT -> new VoidPayment(id, reason);
                case RELEASE_STOCK -> new ReleaseStock(id, reason);
            });
        }
        return commands;
    }

    private Transition acknowledge(Compensation compensation) {
        if (!pendingCompensations.remove(compensation)) {
            return ack();
        }
        if (!pendingCompensations.isEmpty()) {
            // The assignment is cancelled, so nobody has the goods: now undo payment and stock (ADR-0016).
            List<Record> next = compensation == Compensation.CANCEL_ASSIGNMENT
                    ? commandsFor(pendingCompensations, cancelReason)
                    : List.of();
            return new Transition(status, status, next, ReplyOutcome.ACK, compensation + "_ACKNOWLEDGED");
        }
        OrderStatus from = status;
        status = OrderStatus.CANCELLED;
        step = SagaStep.DONE;
        return new Transition(from, status, List.of(), ReplyOutcome.APPLIED, cancelReason);
    }

    private Transition late(String reason, Record command) {
        return new Transition(status, status, List.of(command), ReplyOutcome.LATE, reason);
    }

    private Transition ack() {
        return new Transition(status, status, List.of(), ReplyOutcome.ACK, null);
    }

    private AuthorizePayment authorizePayment() {
        Money total = total();
        return new AuthorizePayment(id, customerId, total.amountMinor(), total.currency(), paymentMethodToken, storeId,
                itemsSubtotal.amountMinor(), deliveryFee.amountMinor());
    }

    private Instant deadline(SagaStep nextStep, Instant now) {
        var timeout = timeouts.of(nextStep);
        return timeout == null ? null : now.plus(timeout);
    }

    public Money total() {
        return itemsSubtotal.plus(deliveryFee);
    }

    public UUID id() { return id; }
    public String customerId() { return customerId; }
    public UUID storeId() { return storeId; }
    public GeoPoint pickup() { return pickup; }
    public GeoPoint dropoff() { return dropoff; }
    public List<LineItem> items() { return items; }
    public Money itemsSubtotal() { return itemsSubtotal; }
    public Money deliveryFee() { return deliveryFee; }
    public String paymentMethodToken() { return paymentMethodToken; }
    public OrderStatus status() { return status; }
    public SagaInstance saga() { return new SagaInstance(step, stepDeadline, pendingCompensations); }
    public UUID riderId() { return riderId; }
    public String cancelReason() { return cancelReason; }

    public record Placed(Order order, Transition transition) {
    }
}
