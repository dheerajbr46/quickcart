package com.quickcart.ridersimulator.sim;

import java.util.random.RandomGenerator;

import com.quickcart.contracts.GeoPoint;

/** Flat-earth helpers; fine over the few kilometres a rider covers. */
final class Geo {

    static final double METRES_PER_DEGREE_LAT = 111_195.0;

    private Geo() {
    }

    /** Moves up to {@code metres} in a straight line; returns {@code to} itself on arrival. */
    static GeoPoint toward(GeoPoint from, GeoPoint to, double metres) {
        double distance = from.distanceMetresTo(to);
        if (distance <= metres) {
            return to;
        }
        double fraction = metres / distance;
        return new GeoPoint(from.lat() + (to.lat() - from.lat()) * fraction, from.lng() + (to.lng() - from.lng()) * fraction);
    }

    /** A uniformly random point in the disc of {@code radius} metres around {@code centre}. */
    static GeoPoint around(GeoPoint centre, double radius, RandomGenerator random) {
        double distance = radius * Math.sqrt(random.nextDouble());
        double theta = 2 * Math.PI * random.nextDouble();
        return new GeoPoint(centre.lat() + distance * Math.cos(theta) / METRES_PER_DEGREE_LAT,
                centre.lng() + distance * Math.sin(theta) / (METRES_PER_DEGREE_LAT * Math.cos(Math.toRadians(centre.lat()))));
    }
}
