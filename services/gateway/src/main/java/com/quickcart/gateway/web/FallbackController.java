package com.quickcart.gateway.web;

import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import reactor.core.publisher.Mono;

/**
 * Circuit-breaker fallback ({@code forward:/fallback/<service>}). Reached only by forwarding: security denies
 * {@code /fallback/**} to clients. A timeout is 504 (the call may still have happened: a client retrying a POST
 * must reuse its Idempotency-Key); an open breaker or a refused connection is 503 with Retry-After: 5; a full
 * bulkhead (too many calls in flight, B37) is 503 UPSTREAM_BUSY with Retry-After: 1.
 */
@RestController
class FallbackController {

    private static final Logger log = LoggerFactory.getLogger(FallbackController.class);

    private final Problems problems;

    FallbackController(Problems problems) {
        this.problems = problems;
    }

    @RequestMapping("/fallback/{service}")
    Mono<Void> fallback(@PathVariable String service, ServerWebExchange exchange) {
        Throwable cause = exchange.getAttribute(ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR);
        if (cause instanceof TimeoutException) {
            log.warn("Call to {} timed out", service);
            return problems.write(exchange, HttpStatus.GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT",
                    service + " did not answer in time; the request may still have been processed");
        }
        if (cause instanceof BulkheadFullException) {
            // Too many calls in flight to this service right now (B37): retry soon; not counted by the breaker.
            exchange.getResponse().getHeaders().set("Retry-After", "1");
            return problems.write(exchange, HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_BUSY",
                    service + " is busy; retry in a second");
        }
        exchange.getResponse().getHeaders().set("Retry-After", "5");
        String code = cause instanceof CallNotPermittedException ? "CIRCUIT_OPEN" : "SERVICE_UNAVAILABLE";
        if (!(cause instanceof CallNotPermittedException)) {
            // A failure the breaker counts: say what it was (an open breaker is visible in its metrics instead).
            log.warn("Call to {} failed: {}", service, String.valueOf(cause));
        }
        return problems.write(exchange, HttpStatus.SERVICE_UNAVAILABLE, code, service + " is unavailable; retry shortly");
    }
}
