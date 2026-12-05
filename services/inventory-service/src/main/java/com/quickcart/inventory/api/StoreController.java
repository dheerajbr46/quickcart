package com.quickcart.inventory.api;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.inventory.application.CatalogService;
import com.quickcart.inventory.application.CatalogService.CatalogPage;
import com.quickcart.inventory.application.CatalogService.PriceQuote;
import com.quickcart.inventory.application.StoreDirectory;
import com.quickcart.inventory.domain.GeoPoint;
import com.quickcart.inventory.domain.Store;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

@RestController
@RequestMapping("/stores")
class StoreController {

    static final int MAX_PRICE_SKUS = 50;

    private final StoreDirectory stores;
    private final CatalogService catalog;

    StoreController(StoreDirectory stores, CatalogService catalog) {
        this.stores = stores;
        this.catalog = catalog;
    }

    @GetMapping("/nearest")
    StoreResponse nearest(
            @RequestParam @DecimalMin("-90") @DecimalMax("90") double lat,
            @RequestParam @DecimalMin("-180") @DecimalMax("180") double lng) {
        GeoPoint point = new GeoPoint(lat, lng);
        Store store = stores.nearestServing(point);
        return StoreResponse.of(store, store.location().distanceMetresTo(point));
    }

    @GetMapping("/{storeId}/products")
    CatalogPage products(
            @PathVariable UUID storeId,
            @RequestParam Optional<String> category,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return catalog.products(storeId, category, page, size);
    }

    @GetMapping("/{storeId}/prices")
    PriceQuote prices(@PathVariable UUID storeId, @RequestParam @NotBlank String skus) {
        Set<String> requested = Arrays.stream(skus.split(","))
                .map(String::trim)
                .filter(sku -> !sku.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (requested.isEmpty() || requested.size() > MAX_PRICE_SKUS) {
            throw new IllegalArgumentException("skus must list 1.." + MAX_PRICE_SKUS + " SKUs");
        }
        return catalog.prices(storeId, requested);
    }

    record StoreResponse(UUID id, String name, double lat, double lng, int serviceRadiusMetres, long distanceMetres) {

        static StoreResponse of(Store store, double distance) {
            return new StoreResponse(store.id(), store.name(), store.location().lat(), store.location().lng(),
                    store.serviceRadiusMetres(), Math.round(distance));
        }
    }
}
