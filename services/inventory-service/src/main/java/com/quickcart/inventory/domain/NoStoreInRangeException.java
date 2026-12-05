package com.quickcart.inventory.domain;

public class NoStoreInRangeException extends RuntimeException {

    public NoStoreInRangeException(GeoPoint point) {
        super("No active store delivers to " + point.lat() + "," + point.lng());
    }
}
