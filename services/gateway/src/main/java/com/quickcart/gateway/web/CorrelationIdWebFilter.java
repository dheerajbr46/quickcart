package com.quickcart.gateway.web;

import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.quickcart.web.correlation.CorrelationIdFilter;

import reactor.core.publisher.Mono;

/**
 * Gives every request an {@code X-Correlation-Id} (kept if the client sent a safe one), forwards it to the service
 * and echoes it in the response. Runs before security, so 401s carry it too.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class CorrelationIdWebFilter implements WebFilter {

    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String id = exchange.getRequest().getHeaders().getFirst(CorrelationIdFilter.HEADER);
        if (id == null || !SAFE.matcher(id).matches()) {
            id = UUID.randomUUID().toString();
        }
        String correlationId = id;
        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(headers -> headers.set(CorrelationIdFilter.HEADER, correlationId)).build();
        exchange.getResponse().getHeaders().set(CorrelationIdFilter.HEADER, correlationId);
        return chain.filter(exchange.mutate().request(request).build());
    }
}
