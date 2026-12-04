package com.quickcart.contracts;

import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Registry of every message type. The {@code eventType} string is the record's simple name, so
 * renaming a record is a breaking wire change.
 */
public final class EventTypes {

    /** A registered message type and the current version of its payload schema. */
    public record Registration(Class<? extends Record> payloadClass, int version) {

        public String eventType() {
            return payloadClass.getSimpleName();
        }
    }

    private static final Map<String, Registration> BY_TYPE = Stream.of(
            entry(ReserveStock.class, 1),
            entry(ConfirmReservation.class, 1),
            entry(ReleaseStock.class, 1),
            entry(CommitStock.class, 1),
            entry(AuthorizePayment.class, 1),
            entry(CapturePayment.class, 1),
            entry(VoidPayment.class, 1),
            entry(AssignRider.class, 1),
            entry(CancelAssignment.class, 1),
            entry(StockReserved.class, 1),
            entry(StockReservationFailed.class, 1),
            entry(ReservationConfirmed.class, 1),
            entry(StockReleased.class, 1),
            entry(StockCommitted.class, 1),
            entry(ReservationExpired.class, 1),
            entry(PaymentAuthorized.class, 1),
            entry(PaymentAuthorizationFailed.class, 1),
            entry(PaymentCaptured.class, 1),
            entry(PaymentVoided.class, 1),
            entry(RiderAssigned.class, 1),
            entry(RiderAssignmentFailed.class, 1),
            entry(AssignmentCancelled.class, 1),
            entry(OrderPickedUp.class, 1),
            entry(OrderDelivered.class, 1),
            entry(OrderStatusChanged.class, 1),
            entry(RiderLocationUpdated.class, 1))
            .collect(Collectors.toUnmodifiableMap(Registration::eventType, Function.identity()));

    private EventTypes() {
    }

    public static Map<String, Registration> all() {
        return BY_TYPE;
    }

    public static Registration byType(String eventType) {
        Registration registration = eventType == null ? null : BY_TYPE.get(eventType);
        if (registration == null) {
            throw new UnknownEventTypeException(eventType);
        }
        return registration;
    }

    public static Registration byClass(Class<?> payloadClass) {
        Registration registration = BY_TYPE.get(payloadClass.getSimpleName());
        if (registration == null || registration.payloadClass() != payloadClass) {
            throw new UnknownEventTypeException(payloadClass.getName());
        }
        return registration;
    }

    private static Registration entry(Class<? extends Record> payloadClass, int version) {
        return new Registration(payloadClass, version);
    }
}
