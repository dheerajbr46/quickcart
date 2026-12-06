package com.quickcart.order.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.LineItem;
import com.quickcart.contracts.OrderStatusChanged;
import com.quickcart.contracts.ReserveStock;
import com.quickcart.web.test.TestTokens;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.order.FakeInventory;
import com.quickcart.order.TestInfrastructure;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import tools.jackson.databind.JsonNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestInfrastructure.class)
class OrderApiIT {

    static final FakeInventory INVENTORY = FakeInventory.INSTANCE;

    @DynamicPropertySource
    static void inventory(DynamicPropertyRegistry registry) {
        registry.add("quickcart.order.inventory.base-url", INVENTORY::baseUrl);
    }

    @LocalServerPort
    int port;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    CircuitBreakerRegistry circuitBreakers;

    RestClient http;

    @BeforeEach
    void setUp() {
        INVENTORY.reset();
        circuitBreakers.circuitBreaker("inventory").reset();
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
    }

    @AfterEach
    void tearDown() {
        INVENTORY.reset();
        circuitBreakers.circuitBreaker("inventory").reset();
    }

    @Test
    void place_accepts_andPersistsOrderSagaHistoryAndOutboxInOneGo() {
        String customer = customer();

        Response response = post(customer, key(), body("tok_visa", item("FLASH-001", 2), item("DAIRY-001", 1)));

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.headers().getFirst("Idempotent-Replayed")).isEqualTo("false");
        UUID orderId = UUID.fromString(response.body().get("orderId").asString());
        assertThat(response.body().get("status").asString()).isEqualTo("PENDING");
        assertThat(response.headers().getLocation()).hasToString("/orders/" + orderId);

        Map<String, Object> order = jdbc.queryForMap("select * from orders where id = ?", orderId);
        assertThat(order).containsEntry("status", "PENDING").containsEntry("store_id", FakeInventory.STORE)
                .containsEntry("items_subtotal_minor", 2L * 9900 + 3200).containsEntry("delivery_fee_minor", 2500L)
                .containsEntry("total_minor", 2L * 9900 + 3200 + 2500).containsEntry("currency", "INR");
        assertThat(jdbc.queryForMap("select current_step, step_deadline is not null as has_deadline from saga_instance where order_id = ?", orderId))
                .containsEntry("current_step", "RESERVE_STOCK").containsEntry("has_deadline", true);
        assertThat(jdbc.queryForList("select coalesce(from_status, '-') || '>' || to_status from order_status_history where order_id = ?",
                String.class, orderId)).containsExactly("->PENDING");

        List<Record> outbox = outbox(orderId);
        assertThat(outbox).hasSize(2);
        assertThat(outbox.get(0)).isEqualTo(new ReserveStock(orderId, FakeInventory.STORE,
                List.of(new LineItem("DAIRY-001", 1), new LineItem("FLASH-001", 2)), 300));
        assertThat(outbox.get(1)).isInstanceOfSatisfying(OrderStatusChanged.class, changed -> {
            assertThat(changed.fromStatus()).isNull();
            assertThat(changed.toStatus()).isEqualTo("PENDING");
            assertThat(changed.customerId()).isEqualTo(customer);
        });
    }

    @Test
    void sameKeyTwice_returnsTheSameOrder_withOneReserveStock_andNoSecondInventoryCall() {
        String customer = customer();
        String key = key();
        Map<String, Object> body = body("tok_visa", item("FLASH-001", 1));

        Response first = post(customer, key, body);
        int inventoryCalls = INVENTORY.calls();
        Response second = post(customer, key, body);

        assertThat(second.status()).isEqualTo(202);
        assertThat(second.headers().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(second.body().get("orderId")).isEqualTo(first.body().get("orderId"));
        assertThat(INVENTORY.calls()).isEqualTo(inventoryCalls);
        assertThat(ordersFor(customer)).isOne();
        assertThat(reserveStockCount(UUID.fromString(first.body().get("orderId").asString()))).isOne();
    }

    @Test
    void sameKeyTwice_itemsReordered_isTheSameRequest() {
        String customer = customer();
        String key = key();

        Response first = post(customer, key, body("tok_visa", item("FLASH-001", 1), item("DAIRY-001", 2)));
        Response second = post(customer, key, body("tok_visa", item("DAIRY-001", 2), item("FLASH-001", 1)));

        assertThat(second.status()).isEqualTo(202);
        assertThat(second.body().get("orderId")).isEqualTo(first.body().get("orderId"));
    }

    @Test
    void sameKey_differentBody_is422_andCreatesNothing() {
        String customer = customer();
        String key = key();
        post(customer, key, body("tok_visa", item("FLASH-001", 1)));

        Response reused = post(customer, key, body("tok_visa", item("FLASH-001", 2)));

        assertThat(reused.status()).isEqualTo(422);
        assertThat(reused.contentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(reused.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(ordersFor(customer)).isOne();
    }

    @Test
    void sameKey_differentCustomers_areIndependentOrders() {
        String key = key();
        Map<String, Object> body = body("tok_visa", item("FLASH-001", 1));

        Response a = post(customer(), key, body);
        Response b = post(customer(), key, body);

        assertThat(a.status()).isEqualTo(202);
        assertThat(b.status()).isEqualTo(202);
        assertThat(a.body().get("orderId")).isNotEqualTo(b.body().get("orderId"));
    }

    @Test
    void concurrentRequestsWithOneKey_createExactlyOneOrder() throws Exception {
        String customer = customer();
        String key = key();
        Map<String, Object> body = body("tok_visa", item("FLASH-001", 1));
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(10);
        List<Future<Response>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 10; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return post(customer, key, body);
                }));
            }
            start.countDown();
            Set<String> orderIds = new HashSet<>();
            for (Future<Response> future : futures) {
                Response response = future.get(1, TimeUnit.MINUTES);
                assertThat(response.status()).isEqualTo(202);
                orderIds.add(response.body().get("orderId").asString());
            }
            assertThat(orderIds).hasSize(1);
            assertThat(ordersFor(customer)).isOne();
            assertThat(reserveStockCount(UUID.fromString(orderIds.iterator().next()))).isOne();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void noStoreInRange_is422_andCreatesNothing() {
        INVENTORY.noStoreInRange();
        String customer = customer();

        Response response = post(customer, key(), body("tok_visa", item("FLASH-001", 1)));

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.code()).isEqualTo("NO_STORE_IN_RANGE");
        assertThat(ordersFor(customer)).isZero();
        assertThat(INVENTORY.nearestCalls()).isOne();   // a 404 answer is not retried
    }

    @Test
    void unknownSku_is422_andInsufficientStock_is409_withTheSkus() {
        Response unknown = post(customer(), key(), body("tok_visa", item("FLASH-001", 1), item("NOPE-1", 1)));
        Response shortStock = post(customer(), key(), body("tok_visa", item("VEG-001", 2)));

        assertThat(unknown.status()).isEqualTo(422);
        assertThat(unknown.code()).isEqualTo("PRODUCT_NOT_AVAILABLE");
        assertThat(unknown.body().get("skus").get(0).asString()).isEqualTo("NOPE-1");
        assertThat(shortStock.status()).isEqualTo(409);
        assertThat(shortStock.code()).isEqualTo("OUT_OF_STOCK");
        assertThat(shortStock.body().get("skus").get(0).asString()).isEqualTo("VEG-001");
    }

    @Test
    void transientInventoryFailures_areRetried() {
        INVENTORY.failNext(2, 503);

        Response response = post(customer(), key(), body("tok_visa", item("FLASH-001", 1)));

        assertThat(response.status()).isEqualTo(202);
        assertThat(INVENTORY.nearestCalls()).isEqualTo(3);
    }

    @Test
    void inventoryDown_is503WithRetryAfter_afterThreeAttempts() {
        INVENTORY.failNext(100, 500);
        String customer = customer();

        Response response = post(customer, key(), body("tok_visa", item("FLASH-001", 1)));

        assertThat(response.status()).isEqualTo(503);
        assertThat(response.code()).isEqualTo("INVENTORY_UNAVAILABLE");
        assertThat(response.headers().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("2");
        assertThat(INVENTORY.nearestCalls()).isEqualTo(3);
        assertThat(ordersFor(customer)).isZero();
    }

    @Test
    void slowInventory_timesOutAt500ms() {
        INVENTORY.delayEveryResponse(Duration.ofSeconds(2));
        long started = System.nanoTime();

        Response response = post(customer(), key(), body("tok_visa", item("FLASH-001", 1)));

        assertThat(response.status()).isEqualTo(503);
        // 3 attempts × 500ms + 2 × 50ms waits; far below 3 × 2s.
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(3500));
    }

    @Test
    void repeatedFailures_openTheBreaker_whichThenFailsFastWithoutCallingInventory() {
        INVENTORY.failNext(1000, 500);
        for (int i = 0; i < 7; i++) {          // 7 requests × 3 attempts = 21 failed calls ≥ minimum 20 in 10s
            post(customer(), key(), body("tok_visa", item("FLASH-001", 1)));
        }
        assertThat(circuitBreakers.circuitBreaker("inventory").getState().name()).isEqualTo("OPEN");
        int calls = INVENTORY.calls();

        Response response = post(customer(), key(), body("tok_visa", item("FLASH-001", 1)));

        assertThat(response.status()).isEqualTo(503);
        assertThat(INVENTORY.calls()).isEqualTo(calls);
    }

    @Test
    void aShortBurstOfFailures_belowTheMinimumCalls_doesNotOpenTheBreaker() {
        INVENTORY.failNext(12, 500);
        for (int i = 0; i < 4; i++) {          // 4 requests × 3 attempts = 12 failed calls < minimum 20
            assertThat(post(customer(), key(), body("tok_visa", item("FLASH-001", 1))).status()).isEqualTo(503);
        }
        assertThat(circuitBreakers.circuitBreaker("inventory").getState().name()).isEqualTo("CLOSED");
        assertThat(post(customer(), key(), body("tok_visa", item("FLASH-001", 1))).status()).isEqualTo(202);
    }

    @Test
    void invalidRequests_are400Problems() {
        assertThat(post(customer(), null, body("tok_visa", item("FLASH-001", 1))).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(post(customer(), key(), body("tok_visa", item("FLASH-001", 11))).status()).isEqualTo(400);
        assertThat(post(customer(), key(), body("tok_visa", item("FLASH-001", 6), item("FLASH-001", 5))).status()).isEqualTo(400);
        assertThat(post(customer(), key(), body("", item("FLASH-001", 1))).status()).isEqualTo(400);
        assertThat(post(customer(), key(), Map.of("dropoff", Map.of("lat", 95, "lng", 78.37), "items", List.of(item("A", 1)),
                "paymentMethodToken", "t")).status()).isEqualTo(400);
        List<Map<String, Object>> tooMany = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            tooMany.add(item("S" + i, 1));
        }
        assertThat(post(customer(), key(), body("tok_visa", tooMany.toArray(Map[]::new))).status()).isEqualTo(400);
        assertThat(INVENTORY.calls()).isZero();
    }

    @Test
    void get_returnsOwnOrderWithHistory_butHidesOtherCustomersOrders() {
        String customer = customer();
        UUID orderId = UUID.fromString(post(customer, key(), body("tok_visa", item("FLASH-001", 1))).body().get("orderId").asString());

        Response own = get(orderId, customer);
        Response other = get(orderId, customer());
        Response missing = get(UUID.randomUUID(), customer);

        assertThat(own.status()).isEqualTo(200);
        assertThat(own.body().get("status").asString()).isEqualTo("PENDING");
        assertThat(own.body().get("totalMinor").asLong()).isEqualTo(9900 + 2500);
        assertThat(own.body().get("items").get(0).get("unitPriceMinor").asLong()).isEqualTo(9900);
        assertThat(own.body().get("history").get(0).get("toStatus").asString()).isEqualTo("PENDING");
        assertThat(own.body().get("pickup").get("lat").asDouble()).isEqualTo(FakeInventory.STORE_LAT);   // store, for the map
        assertThat(other.status()).isEqualTo(404);
        assertThat(other.code()).isEqualTo("ORDER_NOT_FOUND");
        assertThat(missing.status()).isEqualTo(404);
    }

    @Test
    void security_tokenIdentifiesTheCustomer_opsReadAny_othersAreRejected() {
        String customer = customer();
        UUID orderId = UUID.fromString(post(customer, key(), body("tok_visa", item("FLASH-001", 1))).body().get("orderId").asString());

        assertThat(jdbc.queryForObject("select customer_id from orders where id = ?", String.class, orderId))
                .isEqualTo(customer);                                                    // from the token's sub
        assertThat(getAs(orderId, TestTokens.ops()).status()).isEqualTo(200);             // ops read any order
        assertThat(getAs(orderId, null).status()).isEqualTo(401);
        assertThat(getAs(orderId, null).code()).isEqualTo("UNAUTHENTICATED");
        assertThat(getAs(orderId, TestTokens.rider(UUID.randomUUID())).status()).isEqualTo(403);   // wrong role
        Response riderPost = http.post().uri("/orders").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", TestTokens.rider(UUID.randomUUID())).header("Idempotency-Key", key())
                .body(MessagingJson.MAPPER.writeValueAsString(body("tok_visa", item("FLASH-001", 1))))
                .exchange((request, response) -> new Response(response.getStatusCode().value(), response.getHeaders(),
                        MessagingJson.MAPPER.readTree(response.getBody())));
        assertThat(riderPost.status()).isEqualTo(403);
        assertThat(riderPost.code()).isEqualTo("FORBIDDEN");
    }

    @Test
    void deadLetterAdmin_isForOpsOnly() {
        assertThat(http.get().uri("/admin/dlt").<Integer>exchange((rq, rs) -> rs.getStatusCode().value())).isEqualTo(401);
        assertThat(list("/admin/dlt", TestTokens.customer(customer())).status()).isEqualTo(403);
        assertThat(list("/admin/dlt", TestTokens.ops()).status()).isEqualTo(200);
    }

    @Test
    void list_customersSeeOnlyTheirOwn_opsCanFilterByCustomer() {
        String customer = customer();
        String other = customer();
        String first = post(customer, key(), body("tok_visa", item("FLASH-001", 1))).body().get("orderId").asString();
        String second = post(customer, key(), body("tok_visa", item("FLASH-001", 2))).body().get("orderId").asString();
        post(other, key(), body("tok_visa", item("FLASH-001", 1)));

        JsonNode own = list("/orders", TestTokens.customer(customer)).body();
        assertThat(own).hasSize(2);
        assertThat(own.get(0).get("id").asString()).isEqualTo(second);                       // newest first
        assertThat(own.get(1).get("id").asString()).isEqualTo(first);
        assertThat(list("/orders?size=1&page=1", TestTokens.customer(customer)).body().get(0).get("id").asString())
                .isEqualTo(first);
        Response snooping = list("/orders?customerId=" + other, TestTokens.customer(customer));
        assertThat(snooping.status()).isEqualTo(403);
        assertThat(snooping.code()).isEqualTo("NOT_YOUR_ORDERS");
        JsonNode byOps = list("/orders?customerId=" + other, TestTokens.ops()).body();
        assertThat(byOps).hasSize(1);
        assertThat(byOps.get(0).get("customerId").asString()).isEqualTo(other);
    }

    private Response list(String uri, String authorization) {
        return http.get().uri(uri).header("Authorization", authorization)
                .exchange((request, response) -> new Response(response.getStatusCode().value(), response.getHeaders(),
                        MessagingJson.MAPPER.readTree(response.getBody())));
    }

    // --- helpers

    record Response(int status, HttpHeaders headers, JsonNode body) {
        String code() {
            return body.get("code").asString();
        }

        MediaType contentType() {
            return headers.getContentType();
        }
    }

    private Response post(String customer, String key, Map<String, Object> body) {
        return http.post().uri("/orders").contentType(MediaType.APPLICATION_JSON)
                .headers(h -> {
                    h.add("Authorization", TestTokens.customer(customer));
                    if (key != null) {
                        h.add("Idempotency-Key", key);
                    }
                })
                .body(MessagingJson.MAPPER.writeValueAsString(body))
                .exchange((request, response) -> new Response(response.getStatusCode().value(), response.getHeaders(),
                        MessagingJson.MAPPER.readTree(response.getBody())));
    }

    private Response get(UUID orderId, String customer) {
        return getAs(orderId, TestTokens.customer(customer));
    }

    private Response getAs(UUID orderId, String authorization) {
        return http.get().uri("/orders/{id}", orderId).headers(h -> {
                    if (authorization != null) {
                        h.add("Authorization", authorization);
                    }
                })
                .exchange((request, response) -> new Response(response.getStatusCode().value(), response.getHeaders(),
                        MessagingJson.MAPPER.readTree(response.getBody())));
    }

    @SafeVarargs
    private static Map<String, Object> body(String token, Map<String, Object>... items) {
        return Map.of("dropoff", Map.of("lat", 17.4450, "lng", 78.3500), "items", List.of(items), "paymentMethodToken", token);
    }

    private static Map<String, Object> item(String sku, int quantity) {
        return Map.of("sku", sku, "quantity", quantity);
    }

    private static String customer() {
        return "cust-" + UUID.randomUUID();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private int ordersFor(String customer) {
        return jdbc.queryForObject("select count(*) from orders where customer_id = ?", Integer.class, customer);
    }

    private int reserveStockCount(UUID orderId) {
        return jdbc.queryForObject("select count(*) from outbox where message_key = ? and event_type = 'ReserveStock'",
                Integer.class, orderId.toString());
    }

    private List<Record> outbox(UUID orderId) {
        return jdbc.query("select payload::text from outbox where message_key = ? order by seq",
                (rs, n) -> envelopes.payloadOf(MessagingJson.MAPPER.readValue(rs.getString(1), EventEnvelope.class)),
                orderId.toString());
    }
}
