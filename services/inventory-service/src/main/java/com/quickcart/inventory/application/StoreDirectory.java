package com.quickcart.inventory.application;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.quickcart.inventory.config.InventoryProperties;
import com.quickcart.inventory.domain.GeoPoint;
import com.quickcart.inventory.domain.NoStoreInRangeException;
import com.quickcart.inventory.domain.Store;
import com.quickcart.inventory.domain.StoreNotFoundException;
import com.quickcart.inventory.persistence.StoreRepository;

/**
 * Stores change rarely and there are few of them, so the whole list is held in memory and
 * refreshed after a TTL; nearest-store lookups never hit the database or Redis.
 */
@Service
public class StoreDirectory {

    private final StoreRepository stores;
    private final Clock clock;
    private final InventoryProperties properties;
    private volatile Snapshot snapshot;

    StoreDirectory(StoreRepository stores, Clock clock, InventoryProperties properties) {
        this.stores = stores;
        this.clock = clock;
        this.properties = properties;
    }

    public Store nearestServing(GeoPoint point) {
        return all().stream()
                .filter(store -> store.serves(point))
                .min(Comparator.comparingDouble(store -> store.location().distanceMetresTo(point)))
                .orElseThrow(() -> new NoStoreInRangeException(point));
    }

    public Store activeStore(UUID id) {
        return find(id).filter(Store::active).orElseThrow(() -> new StoreNotFoundException(id));
    }

    public Optional<Store> find(UUID id) {
        return all().stream().filter(store -> store.id().equals(id)).findFirst();
    }

    /** Drops the cached list, e.g. after a store is added. */
    public void refresh() {
        snapshot = null;
    }

    private List<Store> all() {
        Snapshot current = snapshot;
        Instant now = clock.instant();
        if (current == null || !now.isBefore(current.loadedAt().plus(properties.storeCacheTtl()))) {
            current = new Snapshot(now, List.copyOf(stores.findAll()));
            snapshot = current;
        }
        return current.stores();
    }

    private record Snapshot(Instant loadedAt, List<Store> stores) {
    }
}
