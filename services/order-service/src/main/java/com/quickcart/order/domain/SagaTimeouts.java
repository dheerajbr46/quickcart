package com.quickcart.order.domain;

import java.time.Duration;
import java.util.Objects;

/** Deadlines from the saga step table (docs/04-order-saga.md). */
public record SagaTimeouts(
        Duration reserveStock,
        Duration authorizePayment,
        Duration assignRider,
        Duration pickup,
        Duration delivery,
        int holdSeconds) {

    public static final SagaTimeouts DEFAULT = new SagaTimeouts(Duration.ofSeconds(10), Duration.ofSeconds(45),
            Duration.ofMinutes(10), Duration.ofMinutes(30), Duration.ofMinutes(60), 300);

    public SagaTimeouts {
        Objects.requireNonNull(reserveStock);
        Objects.requireNonNull(authorizePayment);
        Objects.requireNonNull(assignRider);
        Objects.requireNonNull(pickup);
        Objects.requireNonNull(delivery);
        if (holdSeconds <= 0) {
            throw new IllegalArgumentException("holdSeconds must be positive");
        }
    }

    /** Null for steps that wait for nothing. */
    public Duration of(SagaStep step) {
        return switch (step) {
            case RESERVE_STOCK -> reserveStock;
            case AUTHORIZE_PAYMENT -> authorizePayment;
            case ASSIGN_RIDER -> assignRider;
            case AWAIT_PICKUP -> pickup;
            case AWAIT_DELIVERY -> delivery;
            case COMPENSATING, DONE -> null;
        };
    }
}
