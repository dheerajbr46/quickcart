package com.quickcart.inventory.application;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.quickcart.inventory.config.InventoryProperties;
import com.quickcart.inventory.domain.InsufficientStockException;
import com.quickcart.inventory.domain.ProductNotStockedException;
import com.quickcart.inventory.persistence.CatalogRepository;
import com.quickcart.inventory.persistence.CatalogRepository.StockLevel;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Catalog reads. Product data is cached in Redis per store (it changes rarely); availability is
 * always read from Postgres because it changes with every order. A Redis outage degrades to
 * reading the catalog from Postgres rather than failing the request.
 */
@Service
public class CatalogService {

    private static final Logger log = LoggerFactory.getLogger(CatalogService.class);
    private static final TypeReference<List<CatalogEntry>> ENTRIES = new TypeReference<>() {
    };
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final StoreDirectory stores;
    private final CatalogRepository catalog;
    private final StringRedisTemplate redis;
    private final InventoryProperties properties;

    CatalogService(StoreDirectory stores, CatalogRepository catalog, StringRedisTemplate redis,
            InventoryProperties properties) {
        this.stores = stores;
        this.catalog = catalog;
        this.redis = redis;
        this.properties = properties;
    }

    public CatalogPage products(UUID storeId, Optional<String> category, int page, int size) {
        stores.activeStore(storeId);
        List<CatalogEntry> matching = cachedCatalog(storeId).stream()
                .filter(entry -> category.map(entry.category()::equalsIgnoreCase).orElse(true))
                .toList();
        int from = Math.min(page * size, matching.size());
        List<CatalogEntry> slice = matching.subList(from, Math.min(from + size, matching.size()));
        Map<String, Integer> available = catalog.findAvailable(storeId, slice.stream().map(CatalogEntry::sku).toList());
        List<CatalogItem> items = slice.stream()
                .map(entry -> CatalogItem.of(entry, available.getOrDefault(entry.sku(), 0)))
                .toList();
        return new CatalogPage(items, page, size, matching.size(), (matching.size() + size - 1) / size);
    }

    public PriceQuote prices(UUID storeId, Set<String> skus) {
        stores.activeStore(storeId);
        Map<String, CatalogEntry> bySku = cachedCatalog(storeId).stream()
                .collect(Collectors.toMap(CatalogEntry::sku, Function.identity()));
        Map<String, Integer> available = catalog.findAvailable(storeId, skus);
        List<PriceQuote.Price> prices = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (String sku : skus.stream().sorted().toList()) {
            CatalogEntry entry = bySku.get(sku);
            if (entry == null) {
                unknown.add(sku);
            } else {
                prices.add(new PriceQuote.Price(sku, entry.priceMinor(), entry.currency(), available.getOrDefault(sku, 0)));
            }
        }
        return new PriceQuote(storeId, prices, unknown);
    }

    @Transactional
    public StockLevel adjustStock(UUID storeId, String sku, int delta) {
        stores.activeStore(storeId);
        if (!catalog.isStocked(storeId, sku)) {
            throw new ProductNotStockedException(storeId, sku);
        }
        return catalog.adjustOnHand(storeId, sku, delta).orElseThrow(() -> new InsufficientStockException(sku));
    }

    private List<CatalogEntry> cachedCatalog(UUID storeId) {
        String key = cacheKey(storeId);
        try {
            String cached = redis.opsForValue().get(key);
            if (cached != null) {
                return JSON.readValue(cached, ENTRIES);
            }
        } catch (RuntimeException e) {
            log.warn("Catalog cache read failed for {}; reading from Postgres", storeId, e);
            return catalog.findCatalog(storeId);
        }
        List<CatalogEntry> entries = catalog.findCatalog(storeId);
        try {
            redis.opsForValue().set(key, JSON.writeValueAsString(entries), properties.catalogCacheTtl());
        } catch (RuntimeException e) {
            log.warn("Catalog cache write failed for {}", storeId, e);
        }
        return entries;
    }

    static String cacheKey(UUID storeId) {
        return "inventory:catalog:v1:" + Objects.requireNonNull(storeId);
    }

    public record CatalogItem(String sku, String name, String category, String imageUrl, long priceMinor,
            String currency, int available) {

        static CatalogItem of(CatalogEntry entry, int available) {
            return new CatalogItem(entry.sku(), entry.name(), entry.category(), entry.imageUrl(), entry.priceMinor(),
                    entry.currency(), available);
        }
    }

    public record CatalogPage(List<CatalogItem> content, int page, int size, int totalElements, int totalPages) {
    }

    /** {@code available} is informational; the reservation is what actually claims stock. */
    public record PriceQuote(UUID storeId, List<Price> prices, List<String> unknownSkus) {

        public record Price(String sku, long priceMinor, String currency, int available) {
        }
    }
}
