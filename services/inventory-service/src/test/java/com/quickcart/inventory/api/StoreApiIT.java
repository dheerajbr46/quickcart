package com.quickcart.inventory.api;

import static com.quickcart.inventory.TestInfrastructure.GACHIBOWLI;
import static com.quickcart.inventory.TestInfrastructure.MADHAPUR;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import com.quickcart.web.test.TestTokens;
import com.quickcart.inventory.TestInfrastructure;
import com.quickcart.inventory.application.StoreDirectory;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestInfrastructure.class)
class StoreApiIT {

    @LocalServerPort
    int port;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    StoreDirectory storeDirectory;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })   // assert on errors ourselves
                .build();
    }

    @Test
    void nearest_atAStore_returnsThatStore() {
        Map<String, Object> store = getOk("/stores/nearest?lat=17.4401&lng=78.3489");

        assertThat(store).containsEntry("id", GACHIBOWLI.toString()).containsEntry("distanceMetres", 0);
    }

    @Test
    void nearest_whereRadiiOverlap_picksTheClosest() {
        Map<String, Object> store = getOk("/stores/nearest?lat=17.4470&lng=78.3850");   // ~0.7 km from Madhapur

        assertThat(store).containsEntry("id", MADHAPUR.toString());
    }

    @Test
    void nearest_outsideEveryRadius_is404Problem() {
        ResponseEntity<Map> response = get("/stores/nearest?lat=17.3616&lng=78.4747");   // Charminar

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(response.getBody()).containsEntry("code", "NO_STORE_IN_RANGE");
    }

    @Test
    void nearest_ignoresInactiveStores() {
        UUID inactive = UUID.randomUUID();
        UUID active = UUID.randomUUID();
        jdbc.update("insert into store (id, name, lat, lng, service_radius_m, active) values (?, 'Closed', 12.9716, 77.5946, 5000, false)", inactive);
        jdbc.update("insert into store (id, name, lat, lng, service_radius_m, active) values (?, 'Open', 12.2958, 76.6394, 5000, true)", active);
        storeDirectory.refresh();
        try {
            assertThat(get("/stores/nearest?lat=12.9716&lng=77.5946").getBody()).containsEntry("code", "NO_STORE_IN_RANGE");
            assertThat(getOk("/stores/nearest?lat=12.2958&lng=76.6394")).containsEntry("id", active.toString());
        } finally {
            jdbc.update("delete from store where id in (?, ?)", inactive, active);
            storeDirectory.refresh();
        }
    }

    @Test
    void nearest_withInvalidCoordinates_is400() {
        ResponseEntity<Map> response = get("/stores/nearest?lat=95&lng=78.3");

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody()).containsEntry("code", "VALIDATION_FAILED");
    }

    @Test
    void products_arePagedAndFilteredWithLiveAvailability() {
        Map<String, Object> page = getOk("/stores/" + GACHIBOWLI + "/products?page=1&size=10");
        Map<String, Object> fruits = getOk("/stores/" + GACHIBOWLI + "/products?category=fruits&size=50");

        assertThat(page).containsEntry("page", 1).containsEntry("size", 10)
                .containsEntry("totalElements", 51).containsEntry("totalPages", 6);
        assertThat((List<?>) page.get("content")).hasSize(10);
        List<Map<String, Object>> fruitItems = (List<Map<String, Object>>) fruits.get("content");
        assertThat(fruitItems).hasSize(7).allSatisfy(item -> assertThat(item).containsEntry("category", "fruits"));
        assertThat(fruitItems).filteredOn(item -> "FLASH-001".equals(item.get("sku")))
                .singleElement().satisfies(item -> assertThat(item).containsEntry("available", 100)
                        .containsEntry("priceMinor", 9900).containsEntry("currency", "INR"));
    }

    @Test
    void products_cacheCatalogInRedis_butReadAvailabilityFromPostgres() {
        String key = "inventory:catalog:v1:" + MADHAPUR;
        redis.delete(key);
        getOk("/stores/" + MADHAPUR + "/products?category=dairy");
        assertThat(redis.getExpire(key)).isBetween(1L, 30L);

        jdbc.update("update store_product set price_minor = 1, reserved = 5 where store_id = ? and sku = 'DAIRY-001'", MADHAPUR);
        try {
            Map<String, Object> item = dairy001(MADHAPUR);
            int onHand = jdbc.queryForObject("select on_hand from store_product where store_id = ? and sku = 'DAIRY-001'",
                    Integer.class, MADHAPUR);
            assertThat(item).containsEntry("priceMinor", 2900);          // cached
            assertThat(item).containsEntry("available", onHand - 5);    // live

            redis.delete(key);
            assertThat(dairy001(MADHAPUR)).containsEntry("priceMinor", 1);
        } finally {
            jdbc.update("update store_product set price_minor = 2900, reserved = 0 where store_id = ? and sku = 'DAIRY-001'", MADHAPUR);
            redis.delete(key);
        }
    }

    @Test
    void products_ofUnknownStore_is404() {
        assertThat(get("/stores/" + UUID.randomUUID() + "/products").getBody()).containsEntry("code", "STORE_NOT_FOUND");
    }

    @Test
    void prices_reportKnownAndUnknownSkus() {
        Map<String, Object> quote = getOk("/stores/" + GACHIBOWLI + "/prices?skus=FLASH-001, NOPE-1,DAIRY-001");

        assertThat(quote).containsEntry("storeId", GACHIBOWLI.toString())
                .containsEntry("unknownSkus", List.of("NOPE-1"));
        assertThat((List<Map<String, Object>>) quote.get("prices")).extracting(price -> price.get("sku"), price -> price.get("priceMinor"))
                .containsExactly(org.assertj.core.groups.Tuple.tuple("DAIRY-001", 2900), org.assertj.core.groups.Tuple.tuple("FLASH-001", 9900));
    }

    @Test
    void prices_withTooManySkus_is400() {
        String skus = String.join(",", java.util.stream.IntStream.range(0, 51).mapToObj(i -> "S" + i).toList());

        assertThat(get("/stores/" + GACHIBOWLI + "/prices?skus=" + skus).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void restock_adjustsOnHand_andRefusesToGoBelowReserved() {
        String path = "/admin/stores/" + GACHIBOWLI + "/stock";
        int before = jdbc.queryForObject("select on_hand from store_product where store_id = ? and sku = 'SNACK-001'",
                Integer.class, GACHIBOWLI);
        try {
            Map<String, Object> raised = post(path, Map.of("sku", "SNACK-001", "delta", 10)).getBody();
            assertThat(raised).containsEntry("onHand", before + 10).containsEntry("available", before + 10);

            jdbc.update("update store_product set reserved = 5 where store_id = ? and sku = 'SNACK-001'", GACHIBOWLI);
            ResponseEntity<Map> tooLow = post(path, Map.of("sku", "SNACK-001", "delta", -(before + 10)));
            assertThat(tooLow.getStatusCode().value()).isEqualTo(409);
            assertThat(tooLow.getBody()).containsEntry("code", "INSUFFICIENT_STOCK");

            assertThat(post(path, Map.of("sku", "NOPE-1", "delta", 1)).getBody()).containsEntry("code", "PRODUCT_NOT_STOCKED");
            assertThat(post(path, Map.of("sku", "SNACK-001", "delta", 0)).getStatusCode().value()).isEqualTo(400);
        } finally {
            jdbc.update("update store_product set on_hand = ?, reserved = 0 where store_id = ? and sku = 'SNACK-001'", before, GACHIBOWLI);
        }
    }

    private Map<String, Object> dairy001(UUID store) {
        Map<String, Object> page = getOk("/stores/" + store + "/products?category=dairy");
        return ((List<Map<String, Object>>) page.get("content")).stream()
                .filter(item -> "DAIRY-001".equals(item.get("sku"))).findFirst().orElseThrow();
    }

    private Map<String, Object> getOk(String path) {
        ResponseEntity<Map> response = get(path);
        assertThat(response.getStatusCode().value()).as("GET %s -> %s", path, response.getBody()).isEqualTo(200);
        return response.getBody();
    }

    private ResponseEntity<Map> get(String path) {
        return http.get().uri(path).retrieve().toEntity(Map.class);
    }

    private ResponseEntity<Map> post(String path, Object body) {
        return post(path, body, TestTokens.bearer("01954a5e-3000-7000-8000-000000000002", "admin"));
    }

    private ResponseEntity<Map> post(String path, Object body, String authorization) {
        return http.post().uri(path).contentType(MediaType.APPLICATION_JSON).headers(h -> {
            if (authorization != null) {
                h.add("Authorization", authorization);
            }
        }).body(body).retrieve().toEntity(Map.class);
    }

    @Test
    void stockWrites_needAdmin_catalogReadsNeedNoToken() {
        String path = "/admin/stores/" + GACHIBOWLI + "/stock";
        Map<String, Object> change = Map.of("sku", "SNACK-001", "delta", 1);
        assertThat(post(path, change, null).getStatusCode().value()).isEqualTo(401);
        assertThat(post(path, change, TestTokens.ops()).getStatusCode().value()).isEqualTo(403);
        assertThat(post(path, change, TestTokens.customer("c")).getBody()).containsEntry("code", "FORBIDDEN");
        assertThat(get("/stores/" + GACHIBOWLI + "/prices?skus=SNACK-001").getStatusCode().value()).isEqualTo(200);
    }
}
