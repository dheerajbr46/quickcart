package com.quickcart.order.domain;

import static com.quickcart.order.domain.Compensation.CANCEL_ASSIGNMENT;
import static com.quickcart.order.domain.Compensation.RELEASE_STOCK;
import static com.quickcart.order.domain.Compensation.VOID_PAYMENT;
import static com.quickcart.order.domain.OrderStatus.CANCELLED;
import static com.quickcart.order.domain.OrderStatus.CANCELLING;
import static com.quickcart.order.domain.OrderStatus.CONFIRMED;
import static com.quickcart.order.domain.OrderStatus.DELIVERED;
import static com.quickcart.order.domain.OrderStatus.PENDING;
import static com.quickcart.order.domain.OrderStatus.PICKED_UP;
import static com.quickcart.order.domain.OrderStatus.RIDER_ASSIGNED;
import static com.quickcart.order.domain.OrderStatus.STOCK_RESERVED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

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

class OrderTest {

    static final UUID ID = UUID.fromString("01954a5e-1111-7000-8000-000000000001");
    static final UUID STORE = UUID.fromString("01954a5e-0000-7000-8000-000000000001");
    static final UUID RIDER = UUID.fromString("01954a5e-2222-7000-8000-000000000001");
    static final UUID PAYMENT = UUID.fromString("01954a5e-3333-7000-8000-000000000001");
    static final GeoPoint PICKUP = new GeoPoint(17.4401, 78.3489);
    static final GeoPoint DROPOFF = new GeoPoint(17.4500, 78.3600);
    static final Instant T0 = Instant.parse("2026-12-04T10:00:00Z");
    static final Instant NOW = T0.plusSeconds(1);

    // Replies, one of each.
    static final Record STOCK_RESERVED_ = new StockReserved(ID, UUID.randomUUID(), T0.plusSeconds(300));
    static final Record STOCK_FAILED = new StockReservationFailed(ID, "OUT_OF_STOCK", List.of("FLASH-001"));
    static final Record RES_EXPIRED = new ReservationExpired(ID);
    static final Record RES_CONFIRMED = new ReservationConfirmed(ID);
    static final Record STOCK_COMMITTED = new StockCommitted(ID);
    static final Record STOCK_RELEASED = new StockReleased(ID, "x");
    static final Record PAY_AUTHORIZED = new PaymentAuthorized(ID, PAYMENT, 12400, "INR");
    static final Record PAY_FAILED = new PaymentAuthorizationFailed(ID, "DECLINED");
    static final Record PAY_VOIDED = new PaymentVoided(ID, PAYMENT);
    static final Record PAY_CAPTURED = new PaymentCaptured(ID, PAYMENT, 12400, "INR");
    static final Record RIDER_ASSIGNED_ = new RiderAssigned(ID, RIDER, 600);
    static final Record RIDER_FAILED = new RiderAssignmentFailed(ID, "NO_RIDER_AVAILABLE");
    static final Record PICKED = new OrderPickedUp(ID, RIDER, T0);
    static final Record DELIVERED_ = new OrderDelivered(ID, RIDER, T0);
    static final Record ASSIGNMENT_CANCELLED = new AssignmentCancelled(ID, RIDER);

    static final List<Record> ALL_REPLIES = List.of(STOCK_RESERVED_, STOCK_FAILED, RES_EXPIRED, RES_CONFIRMED, STOCK_COMMITTED,
            STOCK_RELEASED, PAY_AUTHORIZED, PAY_FAILED, PAY_VOIDED, PAY_CAPTURED, RIDER_ASSIGNED_, RIDER_FAILED, PICKED,
            DELIVERED_, ASSIGNMENT_CANCELLED);

    static final Record AUTHORIZE = new AuthorizePayment(ID, "cust-1", 12400, "INR", "tok_visa", STORE, 9900, 2500);
    static final Record ASSIGN = new AssignRider(ID, STORE, PICKUP, DROPOFF);

    static Order inState(OrderStatus status, Set<Compensation> pending) {
        SagaStep step = switch (status) {
            case PENDING -> SagaStep.RESERVE_STOCK;
            case STOCK_RESERVED -> SagaStep.AUTHORIZE_PAYMENT;
            case CONFIRMED -> SagaStep.ASSIGN_RIDER;
            case RIDER_ASSIGNED -> SagaStep.AWAIT_PICKUP;
            case PICKED_UP -> SagaStep.AWAIT_DELIVERY;
            case CANCELLING -> SagaStep.COMPENSATING;
            case DELIVERED, CANCELLED -> SagaStep.DONE;
        };
        Duration timeout = SagaTimeouts.DEFAULT.of(step);
        return Order.restore(ID, "cust-1", STORE, PICKUP, DROPOFF, List.of(new LineItem("FLASH-001", 1)),
                new Money(9900, "INR"), new Money(2500, "INR"), "tok_visa", SagaTimeouts.DEFAULT, status,
                new SagaInstance(step, timeout == null ? null : T0.plus(timeout), pending),
                status.ordinal() >= RIDER_ASSIGNED.ordinal() && status != CANCELLING && status != CANCELLED ? RIDER : null,
                status == CANCELLING || status == CANCELLED ? "EARLIER" : null);
    }

    static Order inState(OrderStatus status) {
        return inState(status, status == CANCELLING ? EnumSet.allOf(Compensation.class) : Set.of());
    }

    /** Every row of the step table and every rule of "Late replies": (state, reply) → (state, commands, outcome). */
    static Stream<Arguments> transitionTable() {
        return Stream.of(
                // happy path
                row(PENDING, STOCK_RESERVED_, STOCK_RESERVED, List.of(AUTHORIZE), ReplyOutcome.APPLIED),
                row(STOCK_RESERVED, PAY_AUTHORIZED, CONFIRMED, List.of(new ConfirmReservation(ID), ASSIGN), ReplyOutcome.APPLIED),
                row(CONFIRMED, RIDER_ASSIGNED_, RIDER_ASSIGNED, List.of(), ReplyOutcome.APPLIED),
                row(RIDER_ASSIGNED, PICKED, PICKED_UP, List.of(new CommitStock(ID), new CapturePayment(ID)), ReplyOutcome.APPLIED),
                row(PICKED_UP, DELIVERED_, DELIVERED, List.of(), ReplyOutcome.APPLIED),
                // failures (step table "on failure")
                row(PENDING, STOCK_FAILED, CANCELLED, List.of(new ReleaseStock(ID, "STOCK_UNAVAILABLE")), ReplyOutcome.APPLIED),
                row(STOCK_RESERVED, PAY_FAILED, CANCELLING,
                        List.of(new VoidPaymentRow("PAYMENT_DECLINED").cmd(), new ReleaseStock(ID, "PAYMENT_DECLINED")), ReplyOutcome.APPLIED),
                // with an assignment to undo, it goes first and alone (ADR-0016): payment/stock wait for its answer
                row(CONFIRMED, RIDER_FAILED, CANCELLING, List.of(new CancelAssignment(ID, "NO_RIDER")), ReplyOutcome.APPLIED),
                // late replies (rule 3)
                row(CANCELLING, PAY_AUTHORIZED, CANCELLING, List.of(new VoidPaymentRow("LATE_AUTHORIZATION").cmd()), ReplyOutcome.LATE),
                row(CANCELLED, PAY_AUTHORIZED, CANCELLED, List.of(new VoidPaymentRow("LATE_AUTHORIZATION").cmd()), ReplyOutcome.LATE),
                row(CANCELLED, STOCK_RESERVED_, CANCELLED, List.of(new ReleaseStock(ID, "LATE_RESERVATION")), ReplyOutcome.LATE),
                row(CANCELLING, RIDER_ASSIGNED_, CANCELLING, List.of(new CancelAssignment(ID, "LATE_ASSIGNMENT")), ReplyOutcome.LATE),
                row(CANCELLED, RIDER_ASSIGNED_, CANCELLED, List.of(new CancelAssignment(ID, "LATE_ASSIGNMENT")), ReplyOutcome.LATE),
                row(CONFIRMED, RES_EXPIRED, CANCELLING, List.of(new CancelAssignment(ID, "RESERVATION_EXPIRED")), ReplyOutcome.APPLIED),
                row(RIDER_ASSIGNED, RES_EXPIRED, CANCELLING, List.of(new CancelAssignment(ID, "RESERVATION_EXPIRED")), ReplyOutcome.APPLIED),
                // pivot (B39): picked up before the assignment cancel was answered → forward, not compensate
                row(CANCELLING, PICKED, PICKED_UP, List.of(new CommitStock(ID), new CapturePayment(ID)), ReplyOutcome.APPLIED),
                // acks: recorded, no state change, in any state
                row(CONFIRMED, RES_CONFIRMED, CONFIRMED, List.of(), ReplyOutcome.ACK),
                row(RIDER_ASSIGNED, RES_CONFIRMED, RIDER_ASSIGNED, List.of(), ReplyOutcome.ACK),
                row(PICKED_UP, STOCK_COMMITTED, PICKED_UP, List.of(), ReplyOutcome.ACK),
                row(DELIVERED, STOCK_COMMITTED, DELIVERED, List.of(), ReplyOutcome.ACK),
                row(PICKED_UP, PAY_CAPTURED, PICKED_UP, List.of(), ReplyOutcome.ACK),
                row(DELIVERED, PAY_CAPTURED, DELIVERED, List.of(), ReplyOutcome.ACK),
                row(CANCELLED, STOCK_RELEASED, CANCELLED, List.of(), ReplyOutcome.ACK),
                row(CANCELLED, PAY_VOIDED, CANCELLED, List.of(), ReplyOutcome.ACK),
                row(CANCELLED, ASSIGNMENT_CANCELLED, CANCELLED, List.of(), ReplyOutcome.ACK),
                // compensation acks while CANCELLING with all three pending: one removed, still CANCELLING
                row(CANCELLING, STOCK_RELEASED, CANCELLING, List.of(), ReplyOutcome.ACK),
                row(CANCELLING, PAY_VOIDED, CANCELLING, List.of(), ReplyOutcome.ACK),
                // ...and the assignment's cancel releases the deferred payment and stock compensations
                row(CANCELLING, ASSIGNMENT_CANCELLED, CANCELLING,
                        List.of(new VoidPaymentRow("EARLIER").cmd(), new ReleaseStock(ID, "EARLIER")), ReplyOutcome.ACK),
                // stale examples
                row(STOCK_RESERVED, RES_EXPIRED, STOCK_RESERVED, List.of(), ReplyOutcome.STALE),
                row(STOCK_RESERVED, STOCK_RESERVED_, STOCK_RESERVED, List.of(), ReplyOutcome.STALE),
                row(DELIVERED, PICKED, DELIVERED, List.of(), ReplyOutcome.STALE),
                row(PENDING, PAY_AUTHORIZED, PENDING, List.of(), ReplyOutcome.STALE),
                row(PICKED_UP, RES_EXPIRED, PICKED_UP, List.of(), ReplyOutcome.STALE),
                row(CANCELLED, STOCK_FAILED, CANCELLED, List.of(), ReplyOutcome.STALE));
    }

    /** VoidPayment is spelled through a helper only to keep the table rows short. */
    record VoidPaymentRow(String reason) {
        Record cmd() {
            return new com.quickcart.contracts.VoidPayment(ID, reason);
        }
    }

    static Arguments row(OrderStatus from, Record reply, OrderStatus to, List<Record> commands, ReplyOutcome outcome) {
        return Arguments.of(from, reply.getClass().getSimpleName(), reply, to, commands, outcome);
    }

    @ParameterizedTest(name = "{0} + {1} → {3}")
    @MethodSource("transitionTable")
    void apply(OrderStatus from, String replyName, Record reply, OrderStatus to, List<Record> commands, ReplyOutcome outcome) {
        Order order = inState(from);

        Transition transition = order.apply(reply, NOW);

        assertThat(transition.from()).isEqualTo(from);
        assertThat(transition.to()).isEqualTo(to);
        assertThat(order.status()).isEqualTo(to);
        assertThat(transition.commands()).containsExactlyElementsOf(commands);
        assertThat(transition.outcome()).isEqualTo(outcome);
    }

    /** No (state, reply) pair throws: anything unexpected is STALE, never an exception that would dead-letter it. */
    @Test
    void everyStateAndReplyCombination_isHandledWithoutThrowing() {
        for (OrderStatus status : OrderStatus.values()) {
            for (Record reply : ALL_REPLIES) {
                Transition t = inState(status).apply(reply, NOW);
                assertThat(t.outcome()).isNotNull();
                if (t.outcome() == ReplyOutcome.STALE) {
                    assertThat(t.commands()).isEmpty();
                    assertThat(t.statusChanged()).isFalse();
                }
            }
        }
    }

    /** A terminal order never leaves its terminal state, whatever arrives. */
    @Test
    void terminalStates_areAbsorbing() {
        for (OrderStatus terminal : List.of(DELIVERED, CANCELLED)) {
            for (Record reply : ALL_REPLIES) {
                assertThat(inState(terminal).apply(reply, NOW).to()).as("%s + %s", terminal, reply).isEqualTo(terminal);
            }
        }
    }

    @Test
    void place_startsPendingWithReserveStock_andTheReserveDeadline() {
        Order.Placed placed = Order.place(ID, "cust-1", STORE, PICKUP, DROPOFF, List.of(new LineItem("FLASH-001", 1)),
                new Money(9900, "INR"), new Money(2500, "INR"), "tok_visa", SagaTimeouts.DEFAULT, T0);

        assertThat(placed.order().status()).isEqualTo(PENDING);
        assertThat(placed.transition().from()).isNull();
        assertThat(placed.transition().statusChanged()).isTrue();
        assertThat(placed.order().saga()).isEqualTo(new SagaInstance(SagaStep.RESERVE_STOCK, T0.plusSeconds(10), Set.of()));
        assertThat(placed.transition().commands())
                .containsExactly(new ReserveStock(ID, STORE, List.of(new LineItem("FLASH-001", 1)), 300));
        assertThat(placed.order().total()).isEqualTo(new Money(12400, "INR"));
    }

    @Test
    void eachAdvance_setsTheNextStepAndItsDeadline() {
        Order order = inState(PENDING);
        order.apply(STOCK_RESERVED_, NOW);
        assertThat(order.saga()).isEqualTo(new SagaInstance(SagaStep.AUTHORIZE_PAYMENT, NOW.plusSeconds(45), Set.of()));
        order.apply(PAY_AUTHORIZED, NOW);
        assertThat(order.saga()).isEqualTo(new SagaInstance(SagaStep.ASSIGN_RIDER, NOW.plus(Duration.ofMinutes(10)), Set.of()));
        order.apply(RIDER_ASSIGNED_, NOW);
        assertThat(order.saga()).isEqualTo(new SagaInstance(SagaStep.AWAIT_PICKUP, NOW.plus(Duration.ofMinutes(30)), Set.of()));
        assertThat(order.riderId()).isEqualTo(RIDER);
        order.apply(PICKED, NOW);
        assertThat(order.saga()).isEqualTo(new SagaInstance(SagaStep.AWAIT_DELIVERY, NOW.plus(Duration.ofMinutes(60)), Set.of()));
        order.apply(DELIVERED_, NOW);
        assertThat(order.saga()).isEqualTo(new SagaInstance(SagaStep.DONE, null, Set.of()));
    }

    @Test
    void cancelling_becomesCancelledOnlyWhenTheLastCompensationIsAcknowledged_inAnyOrder() {
        for (List<Record> acks : List.of(List.of(STOCK_RELEASED, PAY_VOIDED, ASSIGNMENT_CANCELLED),
                List.of(ASSIGNMENT_CANCELLED, PAY_VOIDED, STOCK_RELEASED), List.of(PAY_VOIDED, STOCK_RELEASED, ASSIGNMENT_CANCELLED))) {
            Order order = inState(CONFIRMED);
            order.apply(RIDER_FAILED, NOW);
            assertThat(order.saga().pendingCompensations()).containsExactlyInAnyOrder(CANCEL_ASSIGNMENT, VOID_PAYMENT, RELEASE_STOCK);
            assertThat(order.saga().stepDeadline()).isNull();

            assertThat(order.apply(acks.get(0), NOW).statusChanged()).isFalse();
            assertThat(order.apply(acks.get(0), NOW).outcome()).isEqualTo(ReplyOutcome.ACK);   // duplicate ack: harmless
            assertThat(order.apply(acks.get(1), NOW).statusChanged()).isFalse();
            Transition last = order.apply(acks.get(2), NOW);

            assertThat(last.from()).isEqualTo(CANCELLING);
            assertThat(last.to()).isEqualTo(CANCELLED);
            assertThat(last.reason()).isEqualTo("NO_RIDER");
            assertThat(order.saga()).isEqualTo(new SagaInstance(SagaStep.DONE, null, Set.of()));
            assertThat(order.cancelReason()).isEqualTo("NO_RIDER");
        }
    }

    /**
     * B39: the rider timeout fired while the rider's pickup/delivery events were still in flight (Kafka down). The
     * old saga voided the payment and released the stock in the same breath as cancelling the assignment, for goods
     * already handed over. Now: cancel the assignment only; the pickup that arrives instead moves the order forward.
     */
    @Test
    void riderTimeout_racingAPickup_goesForward_andNeverVoidsThePayment() {
        Order order = inState(CONFIRMED);
        Transition timeout = order.onTimeout(order.saga().stepDeadline().plusMillis(1));
        assertThat(timeout.commands()).containsExactly(new CancelAssignment(ID, "RIDER_TIMEOUT"));

        Transition picked = order.apply(PICKED, NOW);
        assertThat(picked.to()).isEqualTo(PICKED_UP);
        assertThat(picked.commands()).containsExactly(new CommitStock(ID), new CapturePayment(ID));
        assertThat(order.cancelReason()).isNull();
        assertThat(order.riderId()).isEqualTo(RIDER);
        assertThat(order.apply(DELIVERED_, NOW).to()).isEqualTo(DELIVERED);
    }

    @Test
    void riderTimeout_whenDispatchCancels_thenVoidsAndReleases_thenCancelled() {
        Order order = inState(CONFIRMED);
        order.onTimeout(order.saga().stepDeadline().plusMillis(1));

        Transition cancelled = order.apply(ASSIGNMENT_CANCELLED, NOW);
        assertThat(cancelled.commands()).containsExactly(new VoidPaymentRow("RIDER_TIMEOUT").cmd(),
                new ReleaseStock(ID, "RIDER_TIMEOUT"));
        assertThat(order.apply(PICKED, NOW).outcome()).isEqualTo(ReplyOutcome.STALE);   // cancel confirmed: no pivot
        order.apply(PAY_VOIDED, NOW);
        assertThat(order.apply(STOCK_RELEASED, NOW).to()).isEqualTo(CANCELLED);
        assertThat(order.cancelReason()).isEqualTo("RIDER_TIMEOUT");
    }

    @Test
    void ackForACompensationThatWasNotPending_doesNotCompleteCancellation() {
        Order order = inState(CANCELLING, EnumSet.of(VOID_PAYMENT, RELEASE_STOCK));

        Transition t = order.apply(ASSIGNMENT_CANCELLED, NOW);

        assertThat(t.outcome()).isEqualTo(ReplyOutcome.ACK);
        assertThat(order.saga().pendingCompensations()).containsExactlyInAnyOrder(VOID_PAYMENT, RELEASE_STOCK);
    }

    static Stream<Arguments> timeouts() {
        return Stream.of(
                Arguments.of(PENDING, CANCELLED, List.of(new ReleaseStock(ID, "STOCK_TIMEOUT")), ReplyOutcome.APPLIED, "STOCK_TIMEOUT"),
                Arguments.of(STOCK_RESERVED, CANCELLING, List.of(new VoidPaymentRow("PAYMENT_TIMEOUT").cmd(),
                        new ReleaseStock(ID, "PAYMENT_TIMEOUT")), ReplyOutcome.APPLIED, "PAYMENT_TIMEOUT"),
                Arguments.of(CONFIRMED, CANCELLING, List.of(new CancelAssignment(ID, "RIDER_TIMEOUT")), ReplyOutcome.APPLIED,
                        "RIDER_TIMEOUT"),
                Arguments.of(RIDER_ASSIGNED, RIDER_ASSIGNED, List.of(), ReplyOutcome.ALERT, "PICKUP_OVERDUE"),
                Arguments.of(PICKED_UP, PICKED_UP, List.of(), ReplyOutcome.ALERT, "DELIVERY_OVERDUE"));
    }

    @ParameterizedTest(name = "timeout in {0} → {1} ({4})")
    @MethodSource("timeouts")
    void onTimeout_afterTheDeadline(OrderStatus from, OrderStatus to, List<Record> commands, ReplyOutcome outcome, String reason) {
        Order order = inState(from);
        Instant afterDeadline = order.saga().stepDeadline().plusMillis(1);

        Transition t = order.onTimeout(afterDeadline);

        assertThat(t.to()).isEqualTo(to);
        assertThat(t.commands()).containsExactlyElementsOf(commands);
        assertThat(t.outcome()).isEqualTo(outcome);
        assertThat(t.reason()).isEqualTo(reason);
        // Fires once: the deadline is cleared, so the scanner will not pick the saga up again.
        assertThat(order.saga().stepDeadline()).isNull();
        assertThat(order.onTimeout(afterDeadline.plusSeconds(3600)).outcome()).isEqualTo(ReplyOutcome.NOT_DUE);
    }

    @Test
    void onTimeout_beforeTheDeadline_doesNothing() {
        Order order = inState(STOCK_RESERVED);

        Transition t = order.onTimeout(order.saga().stepDeadline().minusMillis(1));

        assertThat(t.outcome()).isEqualTo(ReplyOutcome.NOT_DUE);
        assertThat(order.status()).isEqualTo(STOCK_RESERVED);
    }

    @Test
    void lateAuthorizationAfterTimeout_isVoided_soMoneyIsNeverStuck() {
        Order order = inState(STOCK_RESERVED);
        order.onTimeout(order.saga().stepDeadline().plusMillis(1));

        Transition late = order.apply(PAY_AUTHORIZED, NOW);

        assertThat(late.commands()).containsExactly(new VoidPaymentRow("LATE_AUTHORIZATION").cmd());
        assertThat(order.status()).isEqualTo(CANCELLING);
    }

    @Test
    void money_rejectsNegativesMismatchedCurrenciesAndOverflow() {
        assertThatThrownBy(() -> new Money(-1, "INR")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Money(1, "INR").plus(new Money(1, "USD"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Money(Long.MAX_VALUE, "INR").plus(new Money(1, "INR"))).isInstanceOf(ArithmeticException.class);
        assertThat(new Money(9900, "INR").times(3)).isEqualTo(new Money(29700, "INR"));
    }
}
