package com.quickcart.tracking.application;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.quickcart.contracts.OrderStatusChanged;
import com.quickcart.contracts.RiderAssigned;
import com.quickcart.contracts.RiderLocationUpdated;
import com.quickcart.tracking.fanout.TrackPublisher;
import com.quickcart.tracking.fanout.TrackUpdate;
import com.quickcart.tracking.notify.NotificationSender;
import com.quickcart.tracking.store.TrackStore;

import io.micrometer.core.instrument.MeterRegistry;

/** Turns events into tracking state (Redis), pushes (pub/sub) and notifications. Order: write, then publish. */
@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private static final Map<String, String> NOTIFY = Map.of(
            "CONFIRMED", "Your order is confirmed and being packed.",
            "PICKED_UP", "Your order is out for delivery.",
            "DELIVERED", "Your order has been delivered. Enjoy!",
            "CANCELLED", "Your order was cancelled; any payment hold is released.");

    private final TrackStore store;
    private final TrackPublisher publisher;
    private final NotificationSender notifications;
    private final MeterRegistry meters;

    TrackingService(TrackStore store, TrackPublisher publisher, NotificationSender notifications, MeterRegistry meters) {
        this.store = store;
        this.publisher = publisher;
        this.notifications = notifications;
        this.meters = meters;
    }

    public void onStatus(OrderStatusChanged event) {
        if (!store.applyStatus(event.orderId(), event.customerId(), event.toStatus(), event.reason(), event.at())) {
            meters.counter("quickcart.tracking.stale_status").increment();
            log.debug("Ignoring {} for {}: a newer status is stored", event.toStatus(), event.orderId());
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", event.toStatus());
        data.put("from", event.fromStatus());
        data.put("reason", event.reason());
        data.put("at", event.at().toString());
        publisher.publish(new TrackUpdate(event.orderId(), TrackUpdate.STATUS, data));
        String message = NOTIFY.get(event.toStatus());
        // Marked before sending: at most one message per (order, status), even across redeliveries and instances.
        if (message != null && store.firstNotification(event.orderId(), event.toStatus())) {
            notifications.send(event.customerId(), event.orderId().toString(), message);
            meters.counter("quickcart.notifications.sent", "status", event.toStatus()).increment();
        }
    }

    public void onRiderAssigned(RiderAssigned event) {
        store.assignRider(event.orderId(), event.riderId(), event.etaSeconds());
        publisher.publish(new TrackUpdate(event.orderId(), TrackUpdate.RIDER,
                Map.of("riderId", event.riderId().toString(), "etaSeconds", event.etaSeconds())));
    }

    public void onRiderReleased(UUID orderId, UUID riderId) {
        if (riderId != null) {
            store.releaseRider(riderId, orderId);
        }
    }

    /**
     * The order comes from dispatch's assignment ({@code rider-order:{riderId}}), not from the ping's own
     * {@code activeOrderId}: the rider app is a client, dispatch is the authority on who carries what.
     */
    public void onLocation(RiderLocationUpdated ping) {
        UUID orderId = store.orderOfRider(ping.riderId()).orElse(null);
        if (orderId == null) {
            return;                                  // idle rider: nobody is tracking them
        }
        store.location(orderId, ping.lat(), ping.lng(), ping.at());
        if (!store.tryLocationPush(orderId)) {
            meters.counter("quickcart.tracking.location_throttled").increment();
            return;                                  // stored for the next snapshot, not pushed
        }
        publisher.publish(new TrackUpdate(orderId, TrackUpdate.LOCATION,
                Map.of("lat", ping.lat(), "lng", ping.lng(), "at", ping.at().toString())));
    }
}
