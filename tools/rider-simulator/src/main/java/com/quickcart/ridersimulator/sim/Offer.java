package com.quickcart.ridersimulator.sim;

import java.util.UUID;

import com.quickcart.contracts.GeoPoint;

/** An order offered to, or held by, a rider. {@code pickedUp} is only ever true for a resumed assignment. */
public record Offer(UUID orderId, GeoPoint pickup, GeoPoint dropoff, boolean pickedUp) {

    public Offer(UUID orderId, GeoPoint pickup, GeoPoint dropoff) {
        this(orderId, pickup, dropoff, false);
    }
}
