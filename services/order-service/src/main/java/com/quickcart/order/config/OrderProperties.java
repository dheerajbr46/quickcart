package com.quickcart.order.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import com.quickcart.order.domain.SagaTimeouts;

@ConfigurationProperties("quickcart.order")
public record OrderProperties(
        @DefaultValue("2500") long deliveryFeeMinor,
        @DefaultValue("INR") String currency,
        @DefaultValue Saga saga,
        @DefaultValue Inventory inventory) {

    /** Step deadlines from docs/04-order-saga.md, configurable so tests can shorten them. */
    public record Saga(
            @DefaultValue("20s") Duration reserveStockTimeout,   // > Kafka failover (10s session + rebalance), ADR-0017
            @DefaultValue("45s") Duration authorizePaymentTimeout,
            @DefaultValue("10m") Duration assignRiderTimeout,
            @DefaultValue("30m") Duration pickupTimeout,
            @DefaultValue("60m") Duration deliveryTimeout,
            @DefaultValue("300") int holdSeconds,
            /** How often the timeout scanner looks for sagas past their step deadline. */
            @DefaultValue("1s") Duration scanInterval,
            @DefaultValue("100") int scanBatchSize,
            @DefaultValue("true") boolean scannerEnabled) {

        public SagaTimeouts timeouts() {
            return new SagaTimeouts(reserveStockTimeout, authorizePaymentTimeout, assignRiderTimeout, pickupTimeout,
                    deliveryTimeout, holdSeconds);
        }
    }

    /** One timeout for connect and read: a slow inventory must fail fast, not hold a request thread. */
    public record Inventory(
            @DefaultValue("http://localhost:8082") URI baseUrl,
            @DefaultValue("500ms") Duration timeout) {
    }
}
