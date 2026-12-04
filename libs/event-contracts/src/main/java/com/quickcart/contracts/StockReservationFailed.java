package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.UUID;

/** Event on inventory.events. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StockReservationFailed(
        UUID orderId,
        String reason,
        List<String> unavailableSkus) {

    public StockReservationFailed {
        // A missing list arrives as null; normalise it so readers never see null.
        unavailableSkus = unavailableSkus == null ? List.of() : List.copyOf(unavailableSkus);
    }
}
