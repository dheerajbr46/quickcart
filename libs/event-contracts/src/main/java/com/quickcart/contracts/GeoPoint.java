package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** A WGS84 coordinate. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GeoPoint(
        double lat,
        double lng) {

    private static final double EARTH_RADIUS_METRES = 6_371_008.8;   // mean radius (IUGG)

    /** Great-circle distance (haversine). A method with a parameter, so it is not part of the JSON. */
    public double distanceMetresTo(GeoPoint other) {
        double dLat = Math.toRadians(other.lat - lat);
        double dLng = Math.toRadians(other.lng - lng);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat)) * Math.cos(Math.toRadians(other.lat)) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * EARTH_RADIUS_METRES * Math.asin(Math.min(1, Math.sqrt(a)));
    }
}
