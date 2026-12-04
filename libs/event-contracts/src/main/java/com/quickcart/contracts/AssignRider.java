package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Command on dispatch.commands: find a rider for a confirmed order. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AssignRider(
        UUID orderId,
        UUID storeId,
        GeoPoint pickup,
        GeoPoint dropoff) {
}
