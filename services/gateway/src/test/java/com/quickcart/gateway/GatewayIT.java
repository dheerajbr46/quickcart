package com.quickcart.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.quickcart.web.test.TestTokens;
import com.redis.testcontainers.RedisContainer;

import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The gateway over real HTTP: WireMock plays every service, Redis backs the rate limiter, tokens come from the
 * web-support test-jar (same signature/issuer/audience checks as Keycloak tokens in production).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "quickcart.gateway.order-rate.per-second=5",
        "quickcart.gateway.order-rate.burst=10",
        "resilience4j.timelimiter.configs.default.timeout-duration=700ms",
        "resilience4j.circuitbreaker.instances.payment-service.sliding-window-size=4",
        "resilience4j.circuitbreaker.instances.payment-service.minimum-number-of-calls=4",
        "resilience4j.circuitbreaker.instances.payment-service.wait-duration-in-open-state=60s",
        "resilience4j.bulkhead.instances.inventory-service.max-concurrent-calls=2",
})
class GatewayIT {

    static final String CUSTOMER = "01954a5e-2000-7000-8000-000000000001";
    static final String OTHER_CUSTOMER = "01954a5e-2000-7000-8000-000000000002";
    static final String RIDER = "01954a5e-1000-7000-8000-000000000003";
    static final JsonMapper JSON = JsonMapper.shared();
    static final HttpClient HTTP = HttpClient.newHttpClient();

    static final WireMockServer upstream = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    static final RedisContainer redis = new RedisContainer("redis:7.4.12");

    static {
        upstream.start();
        redis.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String url = "http://127.0.0.1:" + upstream.port();
        registry.add("quickcart.gateway.order-uri", () -> url);
        registry.add("quickcart.gateway.inventory-uri", () -> url);
        registry.add("quickcart.gateway.dispatch-uri", () -> url);
        registry.add("quickcart.gateway.tracking-uri", () -> url);
        registry.add("quickcart.gateway.payment-uri", () -> "http://127.0.0.1:1");   // nothing listens: refused
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", redis::getFirstMappedPort);
    }

    @AfterAll
    static void stop() {
        upstream.stop();
    }

    @Value("${local.server.port}")
    int port;

    @BeforeEach
    void reset() {
        upstream.resetAll();
    }

    HttpResponse<String> send(String method, String path, String authorization, String body, String... headers)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static JsonNode problem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                v -> assertThat(v).startsWith("application/problem+json"));
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("status").asInt()).isEqualTo(status);
        return body;
    }

    @Test
    void placeOrder_isRoutedWithPrefixStripped_tokenRelayed_andCorrelationIdAdded() throws Exception {
        upstream.stubFor(post("/orders").willReturn(aResponse().withStatus(202)
                .withHeader("Content-Type", "application/json").withBody("{\"orderId\":\"o-1\",\"status\":\"PENDING\"}")));
        String token = TestTokens.customer(CUSTOMER);

        HttpResponse<String> response = send("POST", "/api/orders", token, "{}", "Idempotency-Key", "k1");

        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(response.body()).contains("o-1");
        String correlationId = response.headers().firstValue("X-Correlation-Id").orElseThrow();
        upstream.verify(postRequestedFor(urlEqualTo("/orders"))
                .withHeader("Authorization", equalTo(token))               // relayed: the service validates it again
                .withHeader("Idempotency-Key", equalTo("k1"))
                .withHeader("X-Correlation-Id", equalTo(correlationId)));
    }

    @Test
    void clientCorrelationId_isKept() throws Exception {
        upstream.stubFor(get("/orders/o-1").willReturn(aResponse().withStatus(200).withBody("{}")));
        HttpResponse<String> response = send("GET", "/api/orders/o-1", TestTokens.customer(CUSTOMER), null,
                "X-Correlation-Id", "trace-me-123");
        assertThat(response.headers().firstValue("X-Correlation-Id")).hasValue("trace-me-123");
        upstream.verify(getRequestedFor(urlEqualTo("/orders/o-1")).withHeader("X-Correlation-Id", equalTo("trace-me-123")));
    }

    @Test
    void missingOrBadToken_is401Problem_andNothingReachesTheService() throws Exception {
        HttpResponse<String> none = send("GET", "/api/orders/o-1", null, null);
        problem(none, 401, "UNAUTHENTICATED");
        assertThat(none.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
        assertThat(none.headers().firstValue("X-Correlation-Id")).isPresent();
        problem(send("GET", "/api/orders/o-1", "Bearer " + TestTokens.expired(CUSTOMER, "customer"), null), 401, "INVALID_TOKEN");
        problem(send("GET", "/api/orders/o-1", "Bearer " + TestTokens.signedByAnotherKey(CUSTOMER, "customer"), null),
                401, "INVALID_TOKEN");
        problem(send("GET", "/api/orders/o-1", "Bearer " + TestTokens.withAudience("account", CUSTOMER, "customer"), null),
                401, "INVALID_TOKEN");
        assertThat(upstream.getAllServeEvents()).isEmpty();
    }

    @Test
    void wrongRole_is403Problem() throws Exception {
        problem(send("POST", "/api/orders", TestTokens.rider(java.util.UUID.fromString(RIDER)), "{}"), 403, "FORBIDDEN");
        problem(send("POST", "/api/riders/" + RIDER + "/online", TestTokens.customer(CUSTOMER), null), 403, "FORBIDDEN");
        assertThat(upstream.getAllServeEvents()).isEmpty();
    }

    @Test
    void riderRoutes_forRiders() throws Exception {
        upstream.stubFor(post("/riders/" + RIDER + "/online").willReturn(aResponse().withStatus(204)));
        assertThat(send("POST", "/api/riders/" + RIDER + "/online", TestTokens.rider(java.util.UUID.fromString(RIDER)), null)
                .statusCode()).isEqualTo(204);
    }

    @Test
    void catalogReads_arePublic_butWritesNeedAdmin() throws Exception {
        upstream.stubFor(get(urlPathEqualTo("/stores/nearest")).willReturn(aResponse().withStatus(200).withBody("[]")));
        assertThat(send("GET", "/api/stores/nearest?lat=17.44&lng=78.35", null, null).statusCode()).isEqualTo(200);
        problem(send("POST", "/api/stores/s1/stock", TestTokens.customer(CUSTOMER), "{}"), 403, "FORBIDDEN");
    }

    @Test
    void pspWebhook_needsNoToken_paymentServiceChecksTheSignature() throws Exception {
        // payment-uri points at a closed port in this test, so "forwarded" shows up as a 5xx, not a 401/403.
        HttpResponse<String> response = send("POST", "/webhooks/psp", null, "{}");
        assertThat(response.statusCode()).isNotIn(401, 403);
    }

    @Test
    void adminAndFallbackPaths_areNotExposed_evenToOps() throws Exception {
        problem(send("GET", "/admin/dlt", TestTokens.ops(), null), 403, "FORBIDDEN");
        problem(send("GET", "/fallback/order-service", TestTokens.ops(), null), 403, "FORBIDDEN");
        problem(send("GET", "/api/nothing-here", TestTokens.ops(), null), 403, "FORBIDDEN");
    }

    @Test
    void placeOrder_isRateLimitedPerCustomer_withProblem429() throws Exception {
        upstream.stubFor(post("/orders").willReturn(aResponse().withStatus(202).withBody("{}")));
        String token = TestTokens.customer("rate-limited-customer");
        List<Integer> statuses = new ArrayList<>();
        HttpResponse<String> limited = null;
        for (int i = 0; i < 20; i++) {
            HttpResponse<String> response = send("POST", "/api/orders", token, "{}");
            statuses.add(response.statusCode());
            if (response.statusCode() == 429) {
                limited = response;
            }
        }
        assertThat(statuses.subList(0, 10)).containsOnly(202);                // burst capacity 10
        assertThat(statuses).contains(429);
        problem(limited, 429, "RATE_LIMITED");
        assertThat(limited.headers().firstValue("X-RateLimit-Remaining")).hasValue("0");
        // Another customer has their own bucket.
        assertThat(send("POST", "/api/orders", TestTokens.customer(OTHER_CUSTOMER), "{}").statusCode()).isEqualTo(202);
        // Reads are not limited.
        upstream.stubFor(get("/orders/x").willReturn(aResponse().withStatus(200).withBody("{}")));
        for (int i = 0; i < 15; i++) {
            assertThat(send("GET", "/api/orders/x", token, null).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void slowService_is504Problem_fromTheTimeLimiter() throws Exception {
        upstream.stubFor(get("/orders/slow").willReturn(aResponse().withStatus(200).withFixedDelay(2_000)));
        JsonNode body = problem(send("GET", "/api/orders/slow", TestTokens.customer(CUSTOMER), null), 504, "UPSTREAM_TIMEOUT");
        assertThat(body.get("detail").asString()).contains("order-service");
    }

    @Test
    void serviceDown_is503WithRetryAfter_thenTheBreakerOpens() throws Exception {
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            HttpResponse<String> response = send("GET", "/api/payments/o-1", TestTokens.customer(CUSTOMER), null);
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.headers().firstValue("Retry-After")).hasValue("5");
            codes.add(JSON.readTree(response.body()).get("code").asString());
        }
        assertThat(codes.subList(0, 4)).containsOnly("SERVICE_UNAVAILABLE");
        assertThat(codes.getLast()).isEqualTo("CIRCUIT_OPEN");
    }

    /**
     * B37: the bulkhead Spring Cloud CircuitBreaker puts around every route rejects calls past its limit. That is
     * local saturation, not a failing service: a fast 503 UPSTREAM_BUSY, and the breaker must not count it (it did,
     * so one burst opened the breaker and turned away every caller for 10s).
     */
    @Test
    void burstPastTheBulkhead_isAFast503Busy_andDoesNotOpenTheBreaker(@Autowired CircuitBreakerRegistry breakers,
            @Autowired BulkheadRegistry bulkheads) throws Exception {
        assertThat(bulkheads.bulkhead("order-service").getBulkheadConfig().getMaxConcurrentCalls()).isEqualTo(200);
        upstream.stubFor(get("/stores/slow").willReturn(aResponse().withStatus(200).withBody("{}").withFixedDelay(400)));
        List<String> outcomes = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int burst = 0; burst < 4; burst++) {
                List<CompletableFuture<HttpResponse<String>>> calls = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    calls.add(CompletableFuture.supplyAsync(() -> {
                        try {
                            return send("GET", "/api/stores/slow", null, null);
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }, pool));
                }
                for (CompletableFuture<HttpResponse<String>> call : calls) {
                    HttpResponse<String> response = call.join();
                    if (response.statusCode() == 200) {
                        outcomes.add("OK");
                    } else {
                        assertThat(response.headers().firstValue("Retry-After")).hasValue("1");
                        outcomes.add(problem(response, 503, "UPSTREAM_BUSY").get("code").asString());
                    }
                }
            }
        }
        assertThat(outcomes).contains("OK", "UPSTREAM_BUSY").doesNotContain("CIRCUIT_OPEN");
        assertThat(outcomes.stream().filter("UPSTREAM_BUSY"::equals).count()).isGreaterThan(16);   // > 50% of 32
        assertThat(breakers.circuitBreaker("inventory-service").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void aServicesOwn503_passesThroughUnchanged() throws Exception {
        upstream.stubFor(post("/orders").willReturn(aResponse().withStatus(503).withHeader("Retry-After", "2")
                .withHeader("Content-Type", "application/problem+json")
                .withBody("{\"status\":503,\"code\":\"INVENTORY_UNAVAILABLE\"}")));
        HttpResponse<String> response = send("POST", "/api/orders", TestTokens.customer("passthrough-customer"), "{}");
        problem(response, 503, "INVENTORY_UNAVAILABLE");
        assertThat(response.headers().firstValue("Retry-After")).hasValue("2");
    }

    @Test
    void track_isRewrittenToTheTrackingPath_andStreams() throws Exception {
        upstream.stubFor(get("/orders/o-9/track").willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "text/event-stream").withBody("event:snapshot\ndata:{}\n\n")));
        HttpResponse<String> response = send("GET", "/api/track/o-9", TestTokens.customer(CUSTOMER), null);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("event:snapshot");
        upstream.verify(getRequestedFor(urlEqualTo("/orders/o-9/track")).withHeader("Authorization", matching("Bearer .+")));
    }

    @Test
    void track_queryToken_isRefusedWhenDisabled() throws Exception {
        String token = TestTokens.token(CUSTOMER, "customer");
        problem(send("GET", "/api/track/o-9?access_token=" + token, null, null), 401, "UNAUTHENTICATED");
    }

    @Test
    void cors_preflightFromTheDemoPage_isAllowed_otherOriginsAreNot() throws Exception {
        HttpResponse<String> allowed = send("OPTIONS", "/api/orders", null, null, "Origin", "http://localhost:8085",
                "Access-Control-Request-Method", "POST", "Access-Control-Request-Headers", "authorization,content-type");
        assertThat(allowed.statusCode()).isEqualTo(200);
        assertThat(allowed.headers().firstValue("Access-Control-Allow-Origin")).hasValue("http://localhost:8085");
        // The track route matches GET only; its preflight must still be answered (B30, found in the browser).
        HttpResponse<String> track = send("OPTIONS", "/api/track/o-1", null, null, "Origin", "http://localhost:8085",
                "Access-Control-Request-Method", "GET", "Access-Control-Request-Headers", "authorization");
        assertThat(track.statusCode()).isEqualTo(200);
        assertThat(track.headers().firstValue("Access-Control-Allow-Origin")).hasValue("http://localhost:8085");
        HttpResponse<String> denied = send("OPTIONS", "/api/orders", null, null, "Origin", "http://evil.example",
                "Access-Control-Request-Method", "POST");
        assertThat(denied.statusCode()).isEqualTo(403);
    }
}
