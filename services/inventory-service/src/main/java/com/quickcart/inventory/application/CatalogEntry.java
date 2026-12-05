package com.quickcart.inventory.application;

/** Cacheable product data for one store: everything except availability. */
public record CatalogEntry(String sku, String name, String category, String imageUrl, long priceMinor, String currency) {
}
