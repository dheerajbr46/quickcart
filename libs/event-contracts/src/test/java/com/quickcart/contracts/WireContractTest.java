package com.quickcart.contracts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** Fails when a change would alter the wire format described in docs/03-events.md. */
class WireContractTest {

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void payloadFieldNames_matchTheDocumentedContract() {
        Map<String, String> actual = Samples.all().collect(Collectors.toMap(
                sample -> sample.getClass().getSimpleName(),
                sample -> String.join(",", mapper.valueToTree(sample).propertyNames())));

        assertThat(actual).containsOnly(
            entry("ReserveStock", "orderId,storeId,items,holdSeconds"),
            entry("ConfirmReservation", "orderId"),
            entry("ReleaseStock", "orderId,reason"),
            entry("CommitStock", "orderId"),
            entry("AuthorizePayment", "orderId,customerId,amountMinor,currency,paymentMethodToken,storeId,itemsSubtotalMinor,deliveryFeeMinor"),
            entry("CapturePayment", "orderId"),
            entry("VoidPayment", "orderId,reason"),
            entry("AssignRider", "orderId,storeId,pickup,dropoff"),
            entry("CancelAssignment", "orderId,reason"),
            entry("StockReserved", "orderId,reservationId,expiresAt"),
            entry("StockReservationFailed", "orderId,reason,unavailableSkus"),
            entry("ReservationConfirmed", "orderId"),
            entry("StockReleased", "orderId,reason"),
            entry("StockCommitted", "orderId"),
            entry("ReservationExpired", "orderId"),
            entry("PaymentAuthorized", "orderId,paymentId,amountMinor,currency"),
            entry("PaymentAuthorizationFailed", "orderId,reason"),
            entry("PaymentCaptured", "orderId,paymentId,amountMinor,currency"),
            entry("PaymentVoided", "orderId,paymentId"),
            entry("RiderAssigned", "orderId,riderId,etaSeconds"),
            entry("RiderAssignmentFailed", "orderId,reason"),
            entry("AssignmentCancelled", "orderId,riderId"),
            entry("OrderPickedUp", "orderId,riderId,at"),
            entry("OrderDelivered", "orderId,riderId,at"),
            entry("OrderStatusChanged", "orderId,customerId,fromStatus,toStatus,reason,at"),
            entry("RiderLocationUpdated", "riderId,lat,lng,at,activeOrderId"));
    }

    @Test
    void registry_containsEveryMessageRecordInThePackage() throws IOException, URISyntaxException {
        Path classes = Path.of(EventTypes.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Set<Class<?>> notMessages = Set.of(EventEnvelope.class, LineItem.class, GeoPoint.class);

        try (Stream<Path> files = Files.list(classes.resolve("com/quickcart/contracts"))) {
            Set<Class<?>> records = files
                    .map(file -> file.getFileName().toString())
                    .filter(name -> name.endsWith(".class") && !name.contains("$") && !name.equals("package-info.class"))
                    .map(name -> load(name.substring(0, name.length() - ".class".length())))
                    .filter(type -> type.isRecord() && !notMessages.contains(type))
                    .collect(Collectors.toSet());

            Set<Class<?>> registered = EventTypes.all().values().stream()
                    .map(EventTypes.Registration::payloadClass)
                    .collect(Collectors.toSet());

            assertThat(records).hasSize(registered.size()).containsAll(registered);
        }
    }

    @Test
    void samples_coverEveryRegisteredType() {
        assertThat(Samples.all().map(sample -> sample.getClass().getSimpleName()))
                .containsExactlyInAnyOrderElementsOf(EventTypes.all().keySet());
    }

    private static Class<?> load(String simpleName) {
        try {
            return Class.forName("com.quickcart.contracts." + simpleName);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }
}
