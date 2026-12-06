package com.quickcart.gateway.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import reactor.netty.channel.AbortedException;
import tools.jackson.databind.json.JsonMapper;

/** B40: a closed pooled connection is a retryable 502, not a 500. */
class ProblemErrorHandlerTest {

    final ProblemErrorHandler handler = new ProblemErrorHandler(new Problems(JsonMapper.shared()));

    @Test
    void closedUpstreamConnection_isRetryable502() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/orders"));
        handler.handle(exchange, new AbortedException("Connection has been closed BEFORE send operation")).block();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(502);
        assertThat(exchange.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo("1");
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("UPSTREAM_CONNECTION_CLOSED");
    }

    @Test
    void anythingElse_staysA500() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/x"));
        handler.handle(exchange, new IllegalStateException("bug")).block();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(500);
    }
}
