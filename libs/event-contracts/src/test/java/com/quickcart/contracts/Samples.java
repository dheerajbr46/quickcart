package com.quickcart.contracts;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/** One instance of every message type. */
final class Samples {

    static final UUID ORDER = UUID.fromString("00000000-0000-7000-8000-000000000001");
    static final UUID STORE = UUID.fromString("00000000-0000-7000-8000-000000000002");
    static final UUID RIDER = UUID.fromString("00000000-0000-7000-8000-000000000003");
    static final UUID OTHER = UUID.fromString("00000000-0000-7000-8000-000000000004");
    static final Instant AT = Instant.parse("2026-12-04T10:15:30.123456Z");

    private Samples() {
    }

    static Stream<Record> all() {
        return Stream.of(
            new ReserveStock(ORDER, STORE, List.of(new LineItem("MILK-1L", 2)), 300),
            new ConfirmReservation(ORDER),
            new ReleaseStock(ORDER, "PAYMENT_FAILED"),
            new CommitStock(ORDER),
            new AuthorizePayment(ORDER, "customer1", 52_500L, "INR", "tok_ok", STORE, 50_000L, 2_500L),
            new CapturePayment(ORDER),
            new VoidPayment(ORDER, "TIMEOUT"),
            new AssignRider(ORDER, STORE, new GeoPoint(17.4401, 78.3489), new GeoPoint(17.4455, 78.3772)),
            new CancelAssignment(ORDER, "TIMEOUT"),
            new StockReserved(ORDER, OTHER, AT),
            new StockReservationFailed(ORDER, "OUT_OF_STOCK", List.of("MILK-1L")),
            new ReservationConfirmed(ORDER),
            new StockReleased(ORDER, "TIMEOUT"),
            new StockCommitted(ORDER),
            new ReservationExpired(ORDER),
            new PaymentAuthorized(ORDER, OTHER, Long.MAX_VALUE, "INR"),
            new PaymentAuthorizationFailed(ORDER, "DECLINED"),
            new PaymentCaptured(ORDER, OTHER, 52_500L, "INR"),
            new PaymentVoided(ORDER, OTHER),
            new RiderAssigned(ORDER, RIDER, 420),
            new RiderAssignmentFailed(ORDER, "NO_RIDERS_AVAILABLE"),
            new AssignmentCancelled(ORDER, null),
            new OrderPickedUp(ORDER, RIDER, AT),
            new OrderDelivered(ORDER, RIDER, AT),
            new OrderStatusChanged(ORDER, "customer1", "PENDING", "STOCK_RESERVED", null, AT),
            new RiderLocationUpdated(RIDER, 17.4401, 78.3489, AT, null));
    }
}
