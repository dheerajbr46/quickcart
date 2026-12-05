package com.quickcart.gateway.web;

import java.util.concurrent.TimeoutException;

import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import reactor.core.publisher.Mono;

/**
 * Circuit-breaker fallback ({@code forward:/fallback/<service>}). Reached only by forwarding: security denies
 * {@code /fallback/**} to clients. A timeout is 504 (the call may still have happened: a client retrying a POST
 * must reuse its Idempotency-Key); an open breaker or a refused connection is 503 with Retry-After.
 */
@RestController
class FallbackController {

    private final Problems problems;

    FallbackController(Problems problems) {
        this.problems = problems;
    }

    @RequestMapping("/fallback/{service}")
    Mono<Void> fallback(@PathVariable String service, ServerWebExchange exchange) {
        Throwable cause = exchange.getAttribute(ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR);
        if (cause instanceof TimeoutException) {
            return problems.write(exchange, HttpStatus.GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT",
                    service + " did not answer in time; the request may still have been processed");
        }
        exchange.getResponse().getHeaders().set("Retry-After", "5");
        String code = cause instanceof CallNotPermittedException ? "CIRCUIT_OPEN" : "SERVICE_UNAVAILABLE";
        return problems.write(exchange, HttpStatus.SERVICE_UNAVAILABLE, code, service + " is unavailable; retry shortly");
    }
}
