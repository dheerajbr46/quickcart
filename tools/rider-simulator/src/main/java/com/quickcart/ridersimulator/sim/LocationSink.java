package com.quickcart.ridersimulator.sim;

import java.time.Instant;
import java.util.UUID;

import com.quickcart.contracts.GeoPoint;

public interface LocationSink {

    void publish(UUID riderId, GeoPoint at, Instant when, UUID activeOrderId);
}
