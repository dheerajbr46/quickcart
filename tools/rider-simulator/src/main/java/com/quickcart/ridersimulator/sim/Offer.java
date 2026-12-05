package com.quickcart.ridersimulator.sim;

import java.util.UUID;

import com.quickcart.contracts.GeoPoint;

public record Offer(UUID orderId, GeoPoint pickup, GeoPoint dropoff) {
}
