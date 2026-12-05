package com.quickcart.inventory.domain;

import java.util.UUID;

public record Store(UUID id, String name, GeoPoint location, int serviceRadiusMetres, boolean active) {

    public boolean serves(GeoPoint point) {
        return active && location.distanceMetresTo(point) <= serviceRadiusMetres;
    }
}
