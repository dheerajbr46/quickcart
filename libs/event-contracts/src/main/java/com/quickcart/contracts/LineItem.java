package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** A SKU and the quantity ordered. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record LineItem(
        String sku,
        int quantity) {
}
