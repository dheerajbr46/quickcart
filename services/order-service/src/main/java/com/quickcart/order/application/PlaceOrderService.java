package com.quickcart.order.application;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.LineItem;
import com.quickcart.messaging.Ids;
import com.quickcart.order.application.OrderExceptions.IdempotencyKeyReused;
import com.quickcart.order.application.OrderExceptions.NoStoreInRange;
import com.quickcart.order.application.OrderExceptions.OutOfStock;
import com.quickcart.order.application.OrderExceptions.ProductsNotAvailable;
import com.quickcart.order.client.InventoryClient;
import com.quickcart.order.client.InventoryClient.NearestStore;
import com.quickcart.order.client.InventoryClient.PriceQuote;
import com.quickcart.order.config.OrderProperties;
import com.quickcart.order.domain.Money;
import com.quickcart.order.domain.Order;
import com.quickcart.order.domain.OrderLines;
import com.quickcart.order.domain.OrderStatus;
import com.quickcart.order.domain.PricedItem;
import com.quickcart.order.domain.SagaTimeouts;
import com.quickcart.order.persistence.OrderRepository;
import com.quickcart.order.persistence.OrderRepository.IdempotencyRecord;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * POST /orders. Remote calls (store lookup, pricing) happen before the transaction; the
 * transaction itself only writes order + saga + history + outbox, so it is short and never waits
 * on the network.
 */
@Service
public class PlaceOrderService {

    private final InventoryClient inventory;
    private final OrderRepository orders;
    private final SagaOutbox sagaOutbox;
    private final TransactionTemplate transactions;
    private final OrderProperties properties;
    private final SagaTimeouts timeouts;
    private final Clock clock;
    private final MeterRegistry meters;

    PlaceOrderService(InventoryClient inventory, OrderRepository orders, SagaOutbox sagaOutbox,
            TransactionTemplate transactions, OrderProperties properties, SagaTimeouts timeouts, Clock clock,
            MeterRegistry meters) {
        this.inventory = inventory;
        this.orders = orders;
        this.sagaOutbox = sagaOutbox;
        this.transactions = transactions;
        this.properties = properties;
        this.timeouts = timeouts;
        this.clock = clock;
        this.meters = meters;
    }

    public PlaceOrderResult place(String customerId, String idempotencyKey, GeoPoint dropoff, List<LineItem> requestedItems,
            String paymentMethodToken) {
        List<LineItem> items = OrderLines.normalize(requestedItems);
        String requestHash = RequestHash.of(dropoff, items, paymentMethodToken);

        var existing = orders.findByIdempotencyKey(customerId, idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), requestHash);
        }

        NearestStore store = inventory.nearestStore(dropoff.lat(), dropoff.lng()).orElseThrow(NoStoreInRange::new);
        List<PricedItem> priced = price(store.id(), items);
        Money subtotal = new Money(0, properties.currency());
        for (PricedItem item : priced) {
            subtotal = subtotal.plus(new Money(item.unitPriceMinor(), properties.currency()).times(item.quantity()));
        }
        Instant now = clock.instant();
        Order.Placed placed = Order.place(Ids.newId(), customerId, store.id(), new GeoPoint(store.lat(), store.lng()), dropoff,
                items, subtotal, new Money(properties.deliveryFeeMinor(), properties.currency()), paymentMethodToken,
                timeouts, now);

        Boolean created = transactions.execute(status -> {
            if (!orders.insert(placed.order(), priced, idempotencyKey, requestHash)) {
                return false;   // a concurrent request with this key won; nothing was written
            }
            sagaOutbox.write(placed.order(), placed.transition(), null, now);
            return true;
        });
        if (!Boolean.TRUE.equals(created)) {
            return replay(orders.findByIdempotencyKey(customerId, idempotencyKey).orElseThrow(), requestHash);
        }
        meters.counter("quickcart.orders.placed").increment();
        return new PlaceOrderResult(placed.order().id(), OrderStatus.PENDING, false);
    }

    private PlaceOrderResult replay(IdempotencyRecord existing, String requestHash) {
        if (!existing.requestHash().equals(requestHash)) {
            throw new IdempotencyKeyReused();
        }
        meters.counter("quickcart.orders.idempotent_replays").increment();
        return new PlaceOrderResult(existing.orderId(), existing.status(), true);
    }

    /** Prices are quoted, not trusted from the client. Stock is checked again, authoritatively, by the reservation. */
    private List<PricedItem> price(UUID storeId, List<LineItem> items) {
        PriceQuote quote = inventory.prices(storeId, items.stream().map(LineItem::sku).toList());
        if (!quote.unknownSkus().isEmpty()) {
            throw new ProductsNotAvailable(quote.unknownSkus());
        }
        Map<String, PriceQuote.Price> bySku = quote.prices().stream()
                .collect(Collectors.toMap(PriceQuote.Price::sku, Function.identity()));
        List<PricedItem> priced = new ArrayList<>();
        List<String> short_ = new ArrayList<>();
        for (LineItem item : items) {
            PriceQuote.Price price = bySku.get(item.sku());
            if (price == null) {
                throw new ProductsNotAvailable(List.of(item.sku()));
            }
            if (!properties.currency().equals(price.currency())) {
                throw new IllegalStateException("Store priced " + item.sku() + " in " + price.currency());
            }
            if (price.available() < item.quantity()) {
                short_.add(item.sku());
            }
            priced.add(new PricedItem(item.sku(), item.quantity(), price.priceMinor()));
        }
        if (!short_.isEmpty()) {
            throw new OutOfStock(short_);   // fail fast; saves a saga that would fail at reservation
        }
        return priced;
    }

    public record PlaceOrderResult(UUID orderId, OrderStatus status, boolean replayed) {
    }
}
