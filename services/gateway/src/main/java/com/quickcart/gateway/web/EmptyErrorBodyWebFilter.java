package com.quickcart.gateway.web;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/**
 * Gateway filters such as {@code RequestRateLimiter} end a request with a bare status ({@code setComplete()}, no
 * body). This turns those into ProblemDetail responses. Proxied responses are written with {@code writeWith}, so a
 * service's own bodies (including empty ones) pass through untouched.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
class EmptyErrorBodyWebFilter implements WebFilter {

    private final Problems problems;

    EmptyErrorBodyWebFilter(Problems problems) {
        this.problems = problems;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String instance = exchange.getRequest().getPath().value();
        ServerHttpResponseDecorator response = new ServerHttpResponseDecorator(exchange.getResponse()) {
            @Override
            public Mono<Void> setComplete() {
                HttpStatusCode status = getStatusCode();
                if (status == null || !status.isError() || isCommitted()) {
                    return super.setComplete();
                }
                String code = status.value() == HttpStatus.TOO_MANY_REQUESTS.value() ? "RATE_LIMITED" : "GATEWAY_ERROR";
                String detail = status.value() == HttpStatus.TOO_MANY_REQUESTS.value()
                        ? "Too many requests; retry shortly" : "The gateway rejected the request";
                return problems.write(getDelegate(), instance, status, code, detail);
            }
        };
        return chain.filter(exchange.mutate().response(response).build());
    }
}
