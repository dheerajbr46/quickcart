package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** A WGS84 coordinate. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GeoPoint(
        double lat,
        double lng) {
}
