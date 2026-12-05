package com.quickcart.dispatch.domain;

import com.quickcart.contracts.GeoPoint;

/** Straight-line ETA at a constant speed: rider → store → customer. Crude, explainable, good enough for a demo. */
public final class Eta {

    private Eta() {
    }

    public static int seconds(GeoPoint rider, GeoPoint pickup, GeoPoint dropoff, double speedKmh) {
        double metres = (rider == null ? 0 : rider.distanceMetresTo(pickup)) + pickup.distanceMetresTo(dropoff);
        return (int) Math.ceil(metres / (speedKmh * 1000 / 3600));
    }
}
