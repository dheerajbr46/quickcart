package com.quickcart.order.client;

import java.io.IOException;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.quickcart.order.config.OrderProperties;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.observation.ObservationRegistry;

/**
 * Synchronous reads from inventory during placement. Every call has a 500ms timeout, goes through
 * a circuit breaker, and is retried up to twice (both calls are GETs, so retrying is safe).
 * Retry wraps the breaker: each attempt counts towards the failure rate, and an open breaker
 * fails at once instead of being retried.
 */
@Component
public class InventoryClient {

    static final String NAME = "inventory";

    private final RestClient rest;
    private final CircuitBreaker circuitBreaker;
    private final Retry retry;

    InventoryClient(OrderProperties properties, CircuitBreakerRegistry circuitBreakers, RetryRegistry retries,
            ObjectProvider<ObservationRegistry> observations) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(properties.inventory().timeout()).build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(http);
        requestFactory.setReadTimeout(properties.inventory().timeout());
        this.rest = RestClient.builder()
                .baseUrl(properties.inventory().baseUrl().toString())
                .requestFactory(requestFactory)
                .observationRegistry(observations.getIfAvailable(() -> ObservationRegistry.NOOP))
                .build();
        this.circuitBreaker = circuitBreakers.circuitBreaker(NAME);
        this.retry = retries.retry(NAME);
    }

    /** Empty when no store serves the point. */
    public Optional<NearestStore> nearestStore(double lat, double lng) {
        return call(() -> rest.get()
                .uri(uri -> uri.path("/stores/nearest").queryParam("lat", lat).queryParam("lng", lng).build())
                .exchange((request, response) -> {
                    if (response.getStatusCode().is2xxSuccessful()) {
                        return Optional.of(response.bodyTo(NearestStore.class));
                    }
                    if (response.getStatusCode().value() == 404 && "NO_STORE_IN_RANGE".equals(code(response))) {
                        return Optional.<NearestStore>empty();
                    }
                    throw failure("nearest store", response);
                }));
    }

    public PriceQuote prices(UUID storeId, List<String> skus) {
        return call(() -> rest.get()
                .uri(uri -> uri.path("/stores/{storeId}/prices").queryParam("skus", String.join(",", skus)).build(storeId))
                .exchange((request, response) -> {
                    if (response.getStatusCode().is2xxSuccessful()) {
                        return response.bodyTo(PriceQuote.class);
                    }
                    throw failure("prices", response);
                }));
    }

    private <T> T call(Supplier<T> request) {
        Supplier<T> guarded = () -> {
            try {
                return request.get();
            } catch (ResourceAccessException e) {   // timeout, refused connection
                throw new InventoryUnavailableException("Inventory did not answer: " + e.getMessage(), e);
            }
        };
        try {
            return Retry.decorateSupplier(retry, CircuitBreaker.decorateSupplier(circuitBreaker, guarded)).get();
        } catch (CallNotPermittedException e) {
            throw new InventoryUnavailableException("Inventory circuit breaker is open", e);
        }
    }

    private static RuntimeException failure(String what, ConvertibleClientHttpResponse response) throws IOException {
        int status = response.getStatusCode().value();
        if (status >= 500) {
            return new InventoryUnavailableException("Inventory " + what + " failed with " + status, null);
        }
        return new InventoryClientException("Inventory " + what + " rejected the request with " + status);
    }

    private static String code(ConvertibleClientHttpResponse response) {
        try {
            Problem problem = response.bodyTo(Problem.class);
            return problem == null ? null : problem.code();
        } catch (RuntimeException e) {
            return null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Problem(String code) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record NearestStore(UUID id, double lat, double lng) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PriceQuote(UUID storeId, List<Price> prices, List<String> unknownSkus) {

        public PriceQuote {
            prices = prices == null ? List.of() : List.copyOf(prices);
            unknownSkus = unknownSkus == null ? List.of() : List.copyOf(unknownSkus);
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        public record Price(String sku, long priceMinor, String currency, int available) {
        }
    }
}
