package com.quickcart.inventory.api;

import java.util.UUID;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.inventory.application.CatalogService;
import com.quickcart.inventory.persistence.CatalogRepository.StockLevel;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

/** Restock or write off stock. Restricted to the admin role once security lands (task 3.2). */
@RestController
@RequestMapping("/admin/stores")
class AdminStockController {

    private final CatalogService catalog;

    AdminStockController(CatalogService catalog) {
        this.catalog = catalog;
    }

    @PostMapping("/{storeId}/stock")
    StockResponse adjust(@PathVariable UUID storeId, @Valid @RequestBody StockAdjustment adjustment) {
        if (adjustment.delta() == 0) {
            throw new IllegalArgumentException("delta must not be 0");
        }
        StockLevel level = catalog.adjustStock(storeId, adjustment.sku(), adjustment.delta());
        return new StockResponse(level.sku(), level.onHand(), level.reserved(), level.onHand() - level.reserved());
    }

    record StockAdjustment(@NotBlank String sku, int delta) {
    }

    record StockResponse(String sku, int onHand, int reserved, int available) {
    }
}
