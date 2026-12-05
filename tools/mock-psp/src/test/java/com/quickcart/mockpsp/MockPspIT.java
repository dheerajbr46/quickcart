package com.quickcart.mockpsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.quickcart.mockpsp.chaos.Chaos;
import com.quickcart.mockpsp.config.PspProperties;
import com.quickcart.mockpsp.webhook.WebhookSigner;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "quickcart.psp.webhook-secret=test-secret", "quickcart.psp.webhook-retry-backoff=50ms",
        "quickcart.psp.timeout-sleep=300ms", "quickcart.psp.chaos.webhook-delay-ms=50"})
class MockPspIT {

    static final WebhookReceiver RECEIVER = WebhookReceiver.INSTANCE;
    static final JsonMapper JSON = JsonMapper.builder().build();

    @DynamicPropertySource
    static void webhookUrl(DynamicPropertyRegistry registry) {
        registry.add("quickcart.psp.webhook-url", RECEIVER::url);
    }

    @LocalServerPort
    int port;
    @Autowired
    Chaos chaos;
    @Autowired
    PspProperties properties;

    RestClient http;

    @BeforeEach
    void setUp() {
        RECEIVER.reset();
        chaos.update(properties.chaos());
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { }).build();
    }

    @AfterEach
    void tearDown() {
        chaos.update(properties.chaos());
    }

    @Test
    void authorize_is202Pending_thenASignedWebhookAnnouncesTheOutcome() {
        String key = UUID.randomUUID() + ":AUTHORIZE";

        Response response = post("/v1/authorizations", key, Map.of("amountMinor", 12400, "currency", "INR", "token", "tok_visa"));

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body().get("status").asString()).isEqualTo("PENDING");
        String reference = response.body().get("pspReference").asString();
        JsonNode webhook = awaitWebhook(reference, "AUTHORIZATION_SUCCEEDED");
        assertThat(webhook.get("idempotencyKey").asString()).isEqualTo(key);
        assertThat(webhook.get("amountMinor").asLong()).isEqualTo(12400);
        assertThat(get("/v1/authorizations/" + key).body().get("status").asString()).isEqualTo("AUTHORIZED");
    }

    @Test
    void webhookSignature_isHmacOfTheExactBody() {
        String reference = authorize("tok_visa");

        WebhookReceiver.Received received = awaitReceived(reference, "AUTHORIZATION_SUCCEEDED");

        assertThat(received.signature())
                .isEqualTo(WebhookSigner.sign("test-secret", received.body().getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void sameKey_returnsTheSameAuthorization_differentBody_is422() {
        String key = UUID.randomUUID() + ":AUTHORIZE";
        Map<String, Object> body = Map.of("amountMinor", 500, "currency", "INR", "token", "tok_visa");

        Response first = post("/v1/authorizations", key, body);
        Response second = post("/v1/authorizations", key, body);
        Response different = post("/v1/authorizations", key, Map.of("amountMinor", 501, "currency", "INR", "token", "tok_visa"));

        assertThat(second.body().get("pspReference")).isEqualTo(first.body().get("pspReference"));
        assertThat(different.status()).isEqualTo(422);
        await().atMost(Duration.ofSeconds(5)).until(() -> webhooksFor(first.body().get("pspReference").asString()).size() == 1);
    }

    @Test
    void lookup_acceptsTheKeyPercentEncoded_asPaymentServiceSendsIt() {
        String key = UUID.randomUUID() + ":AUTHORIZE";
        post("/v1/authorizations", key, Map.of("amountMinor", 700, "currency", "INR", "token", "tok_visa"));

        // payment-service expands the key as a URI variable, which encodes ':' as %3A.
        java.net.URI encoded = java.net.URI.create("http://127.0.0.1:" + port + "/v1/authorizations/" + key.replace(":", "%3A"));
        Response response = http.get().uri(encoded).exchange((request, r) -> parse(r));

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body().get("idempotencyKey").asString()).isEqualTo(key);
    }

    @Test
    void declineToken_isDeclined() {
        String reference = authorize("tok_decline");

        awaitWebhook(reference, "AUTHORIZATION_DECLINED");
        assertThat(post("/v1/captures", null, Map.of("pspReference", reference)).status()).isEqualTo(409);
    }

    @Test
    void capture_announcesCaptureAndAppearsInTodaysSettlement() {
        String reference = authorize("tok_visa");
        awaitWebhook(reference, "AUTHORIZATION_SUCCEEDED");

        assertThat(post("/v1/captures", null, Map.of("pspReference", reference)).status()).isEqualTo(202);
        assertThat(post("/v1/captures", null, Map.of("pspReference", reference)).status()).isEqualTo(202);   // idempotent

        awaitWebhook(reference, "CAPTURE_SUCCEEDED");
        assertThat(webhooksFor(reference)).hasSize(2);
        JsonNode settlement = get("/v1/settlements?date=" + LocalDate.now(ZoneOffset.UTC)).body();
        assertThat(settlement.valueStream().map(item -> item.get("pspReference").asString())).contains(reference);
    }

    @Test
    void voidBeforeTheAuthorizationResolves_suppressesTheAuthorizationWebhook() {
        chaos.update(withWebhookDelay(500));
        String reference = authorize("tok_visa");

        assertThat(post("/v1/voids", null, Map.of("pspReference", reference)).status()).isEqualTo(202);

        awaitWebhook(reference, "VOID_SUCCEEDED");
        await().pollDelay(Duration.ofMillis(800)).atMost(Duration.ofSeconds(2)).until(() -> true);
        assertThat(webhooksFor(reference)).extracting(w -> w.get("type").asString()).containsExactly("VOID_SUCCEEDED");
    }

    @Test
    void injectedError_is500_andTheRequestWasNotProcessed() {
        chaos.update(new PspProperties.Chaos(0, 1, 0, 0, 0, 0, 50, 0));
        String key = UUID.randomUUID() + ":AUTHORIZE";

        assertThat(post("/v1/authorizations", key, Map.of("amountMinor", 1, "currency", "INR", "token", "t")).status()).isEqualTo(500);
        Response missing = get("/v1/authorizations/" + key);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.body().get("code").asString()).isEqualTo("AUTHORIZATION_NOT_FOUND");
    }

    @Test
    void injectedTimeout_stillProcessesTheRequest() {
        chaos.update(new PspProperties.Chaos(0, 0, 1, 0, 0, 0, 50, 0));
        String key = UUID.randomUUID() + ":AUTHORIZE";
        long started = System.nanoTime();

        post("/v1/authorizations", key, Map.of("amountMinor", 1, "currency", "INR", "token", "t"));

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        assertThat(get("/v1/authorizations/" + key).status()).isEqualTo(200);
    }

    @Test
    void declineRate_declinesAValidCard() {
        chaos.update(new PspProperties.Chaos(1, 0, 0, 0, 0, 0, 50, 0));

        String reference = authorize("tok_visa");

        awaitWebhook(reference, "AUTHORIZATION_DECLINED");
    }

    @Test
    void latency_delaysEveryRequest() {
        chaos.update(new PspProperties.Chaos(0, 0, 0, 300, 300, 0, 50, 0));
        long started = System.nanoTime();

        get("/v1/authorizations/" + UUID.randomUUID() + ":AUTHORIZE");
        authorize("tok_visa");

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
    }

    @Test
    void dropSettlementRate_leavesCapturedItemsOutOfTheSettlement() {
        String reference = authorize("tok_visa");
        awaitWebhook(reference, "AUTHORIZATION_SUCCEEDED");
        post("/v1/captures", null, Map.of("pspReference", reference));
        awaitWebhook(reference, "CAPTURE_SUCCEEDED");
        String today = "/v1/settlements?date=" + LocalDate.now(ZoneOffset.UTC);
        assertThat(get(today).body().valueStream().map(item -> item.get("pspReference").asString())).contains(reference);

        chaos.update(new PspProperties.Chaos(0, 0, 0, 0, 0, 0, 50, 1));

        assertThat(get(today).body().valueStream().map(item -> item.get("pspReference").asString())).doesNotContain(reference);
    }

    @Test
    void failedWebhookDelivery_isRetried() {
        RECEIVER.failNext(2);

        String reference = authorize("tok_visa");

        awaitWebhook(reference, "AUTHORIZATION_SUCCEEDED");
    }

    @Test
    void duplicateWebhookChaos_sendsTheSameEventIdTwice() {
        chaos.update(new PspProperties.Chaos(0, 0, 0, 0, 0, 1, 50, 0));

        String reference = authorize("tok_visa");

        await().atMost(Duration.ofSeconds(5)).until(() -> webhooksFor(reference).size() == 2);
        assertThat(webhooksFor(reference).get(0).get("pspEventId")).isEqualTo(webhooksFor(reference).get(1).get("pspEventId"));
    }

    @Test
    void chaosSettings_canBeReadAndReplacedAtRuntime() {
        Response updated = post("/admin/chaos", null, Map.of("declineRate", 0.5, "errorRate", 0, "timeoutRate", 0,
                "latencyMinMs", 0, "latencyMaxMs", 10, "duplicateWebhookRate", 0, "webhookDelayMs", 50, "dropSettlementRate", 0));

        assertThat(updated.status()).isEqualTo(200);
        assertThat(get("/admin/chaos").body().get("declineRate").asDouble()).isEqualTo(0.5);
        assertThat(post("/admin/chaos", null, Map.of("declineRate", 2)).status()).isEqualTo(400);
    }

    // --- helpers

    /**
     * Parses a JSON response, or fails with everything needed to tell what answered instead. One full build
     * (2026-12-04) got HTML for every request and the cause was never found; if it happens again, this says
     * which server answered and with what.
     */
    private Response parse(org.springframework.http.client.ClientHttpResponse response) throws java.io.IOException {
        int status = response.getStatusCode().value();
        byte[] body = response.getBody().readAllBytes();
        try {
            return new Response(status, JSON.readTree(body));
        } catch (tools.jackson.core.JacksonException e) {
            throw new AssertionError("Expected JSON from the app on port %d but got %d, Content-Type=%s, Server=%s, body: %s"
                    .formatted(port, status, response.getHeaders().getContentType(), response.getHeaders().getFirst("Server"),
                            new String(body, java.nio.charset.StandardCharsets.UTF_8).lines().limit(10).toList()), e);
        }
    }

    record Response(int status, JsonNode body) {
    }

    private PspProperties.Chaos withWebhookDelay(int ms) {
        PspProperties.Chaos c = properties.chaos();
        return new PspProperties.Chaos(c.declineRate(), c.errorRate(), c.timeoutRate(), c.latencyMinMs(), c.latencyMaxMs(),
                c.duplicateWebhookRate(), ms, c.dropSettlementRate());
    }

    private String authorize(String token) {
        return post("/v1/authorizations", UUID.randomUUID() + ":AUTHORIZE", Map.of("amountMinor", 1000, "currency", "INR", "token", token))
                .body().get("pspReference").asString();
    }

    private JsonNode awaitWebhook(String reference, String type) {
        return JSON.readTree(awaitReceived(reference, type).body());
    }

    private WebhookReceiver.Received awaitReceived(String reference, String type) {
        return await().atMost(Duration.ofSeconds(10)).until(() -> RECEIVER.received().stream()
                .filter(r -> { JsonNode n = JSON.readTree(r.body()); return n.get("pspReference").asString().equals(reference)
                        && n.get("type").asString().equals(type); })
                .findFirst().orElse(null), java.util.Objects::nonNull);
    }

    private List<JsonNode> webhooksFor(String reference) {
        return RECEIVER.received().stream().map(r -> JSON.readTree(r.body()))
                .filter(n -> n.get("pspReference").asString().equals(reference)).toList();
    }

    private Response post(String path, String key, Map<String, Object> body) {
        return http.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .headers(h -> { if (key != null) h.add("Idempotency-Key", key); })
                .body(JSON.writeValueAsString(body))
                .exchange((request, response) -> parse(response));
    }

    private Response get(String path) {
        return http.get().uri(path)
                .exchange((request, response) -> parse(response));
    }
}
