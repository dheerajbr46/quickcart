package com.quickcart.order.application;

import java.util.List;
import java.util.UUID;

/** Use-case failures the API maps to problem details. */
public final class OrderExceptions {

    private OrderExceptions() {
    }

    public static class NoStoreInRange extends RuntimeException {
        public NoStoreInRange() {
            super("No store delivers to this location");
        }
    }

    public static class ProductsNotAvailable extends RuntimeException {
        private final List<String> skus;

        public ProductsNotAvailable(List<String> skus) {
            super("Not sold at this store: " + skus);
            this.skus = List.copyOf(skus);
        }

        public List<String> skus() {
            return skus;
        }
    }

    public static class OutOfStock extends RuntimeException {
        private final List<String> skus;

        public OutOfStock(List<String> skus) {
            super("Not enough stock for: " + skus);
            this.skus = List.copyOf(skus);
        }

        public List<String> skus() {
            return skus;
        }
    }

    public static class IdempotencyKeyReused extends RuntimeException {
        public IdempotencyKeyReused() {
            super("This Idempotency-Key was already used with a different request body");
        }
    }

    public static class OrderNotFound extends RuntimeException {
        public OrderNotFound(UUID id) {
            super("Order " + id + " not found");
        }
    }

    public static class NotYourOrders extends RuntimeException {
        public NotYourOrders() {
            super("Customers can only list their own orders");
        }
    }
}
