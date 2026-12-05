package com.quickcart.gateway.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webflux.error.ErrorWebExceptionHandler;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/** Exceptions (no route, upstream refused on a route without a breaker, bugs) as ProblemDetail, before Boot's handler. */
@Component
@Order(-2)
class ProblemErrorHandler implements ErrorWebExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemErrorHandler.class);

    private final Problems problems;

    ProblemErrorHandler(Problems problems) {
        this.problems = problems;
    }

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable error) {
        if (error instanceof ResponseStatusException e) {
            HttpStatusCode status = e.getStatusCode();
            String code = switch (status.value()) {
                case 404 -> "NOT_FOUND";
                case 503 -> "SERVICE_UNAVAILABLE";
                case 504 -> "UPSTREAM_TIMEOUT";
                default -> "GATEWAY_ERROR";
            };
            return problems.write(exchange, status, code, e.getReason() != null ? e.getReason() : status.toString());
        }
        log.error("Unhandled gateway error on {}", exchange.getRequest().getPath(), error);
        return problems.write(exchange, HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Unexpected gateway error");
    }
}
