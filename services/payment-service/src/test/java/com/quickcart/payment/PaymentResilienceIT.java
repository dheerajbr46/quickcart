package com.quickcart.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static com.quickcart.payment.TestInfrastructure.PSP;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.quickcart.contracts.AuthorizePayment;
import com.quickcart.contracts.CapturePayment;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.PaymentAuthorizationFailed;
import com.quickcart.contracts.PaymentAuthorized;
import com.quickcart.contracts.PaymentCaptured;
import com.quickcart.contracts.PaymentVoided;
import com.quickcart.contracts.VoidPayment;
import com.quickcart.messaging.MessagingJson;

import com.quickcart.payment.application.PaymentResolver;
import com.quickcart.payment.application.PaymentService;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * PSP failures (docs/services/payment-service.md): retry with the same Idempotency-Key, timeout → AUTH_UNKNOWN →
 * resolver, circuit breaker, a void racing the authorization, and lost capture/void webhooks. The scheduled resolver
 * is off; tests run a pass explicitly. Each lookup stub is per idempotency key, so other tests' payments (whose
 * lookups WireMock answers with an unmatched 404) are left alone.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "quickcart.payment.webhook-secret=" + TestInfrastructure.WEBHOOK_SECRET,
        "quickcart.payment.psp-timeout=300ms",
        "quickcart.payment.resolver.enabled=false",
        "quickcart.payment.resolver.stale-after=0s",
        "quickcart.payment.resolver.batch-size=1000",
        "resilience4j.retry.instances.psp.wait-duration=10ms"})
@Import(TestInfrastructure.class)
class PaymentResilienceIT {

    static final UUID STORE = UUID.fromString("01954a5e-0000-7000-8000-000000000001");
    static final String ACCEPTED = "{\"pspReference\":\"psp_{{request.headers.[Idempotency-Key]}}\",\"status\":\"PENDING\"}";

    @DynamicPropertySource
    static void psp(DynamicPropertyRegistry registry) {
        registry.add("quickcart.payment.psp-base-url", PSP::baseUrl);
    }

    @LocalServerPort
    int port;
    @Autowired
    PaymentService payments;
    @Autowired
    PaymentResolver resolver;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    CircuitBreakerRegistry breakers;

    RestClient http;

    @BeforeEach
    void setUp() {
        PSP.resetAll();
        breaker().reset();
        PSP.stubFor(post(urlEqualTo("/v1/authorizations")).willReturn(accepted()));
        PSP.stubFor(post(urlEqualTo("/v1/authorizations")).withRequestBody(containing("tok_5xx")).atPriority(1)
                .willReturn(aResponse().withStatus(503)));
        PSP.stubFor(post(urlEqualTo("/v1/authorizations")).withRequestBody(containing("tok_slow")).atPriority(1)
                .willReturn(accepted().withFixedDelay(1_000)));
        PSP.stubFor(post(urlEqualTo("/v1/captures")).willReturn(pending()));
        PSP.stubFor(post(urlEqualTo("/v1/voids")).willReturn(pending()));
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { }).build();
    }

    @AfterEach
    void tearDown() {
        breaker().reset();
    }

    @Test
    void a5xxThenSuccess_isRetriedWithTheSameIdempotencyKey() {
        PSP.stubFor(post(urlEqualTo("/v1/authorizations")).withRequestBody(containing("tok_flaky")).atPriority(1)
                .inScenario("flaky").whenScenarioStateIs(STARTED).willSetStateTo("recovered")
                .willReturn(aResponse().withStatus(503)));
        PSP.stubFor(post(urlEqualTo("/v1/authorizations")).withRequestBody(containing("tok_flaky")).atPriority(1)
                .inScenario("flaky").whenScenarioStateIs("recovered").willReturn(accepted()));
        UUID order = UUID.randomUUID();

        authorize(order, "tok_flaky");

        UUID paymentId = paymentId(order);
        assertThat(status(order)).isEqualTo("AUTH_PENDING");
        assertThat(reference(order)).isEqualTo("psp_" + paymentId + ":AUTHORIZE");
        PSP.verify(2, postRequestedFor(urlEqualTo("/v1/authorizations"))
                .withHeader("Idempotency-Key", equalTo(paymentId + ":AUTHORIZE")));
        assertThat(attempts(paymentId)).containsExactly("UNAVAILABLE:503", "ACCEPTED:202");
    }

    @Test
    void a4xx_isAnAnswer_andIsNotRetried() {
        PSP.stubFor(post(urlEqualTo("/v1/authorizations")).withRequestBody(containing("tok_reject")).atPriority(1)
                .willReturn(aResponse().withStatus(422).withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"code\":\"INVALID_TOKEN\"}")));
        UUID order = UUID.randomUUID();

        authorize(order, "tok_reject");

        assertThat(status(order)).isEqualTo("AUTH_FAILED");
        assertThat(attempts(paymentId(order))).containsExactly("REJECTED:422");
    }

    @Test
    void timeout_isRetried_thenAuthUnknown_andTheResolverFindsItAuthorized() {
        UUID order = UUID.randomUUID();

        authorize(order, "tok_slow");

        UUID paymentId = paymentId(order);
        assertThat(status(order)).isEqualTo("AUTH_UNKNOWN");
        assertThat(attempts(paymentId)).containsExactly("UNAVAILABLE:null", "UNAVAILABLE:null", "UNAVAILABLE:null");
        PSP.verify(3, postRequestedFor(urlEqualTo("/v1/authorizations"))
                .withHeader("Idempotency-Key", equalTo(paymentId + ":AUTHORIZE")));
        assertThat(events(order)).isEmpty();

        lookupAnswers(paymentId, "AUTHORIZED");
        resolver.resolveAll();

        assertThat(status(order)).isEqualTo("AUTHORIZED");
        assertThat(reference(order)).isEqualTo("psp_" + paymentId + ":AUTHORIZE");
        assertThat(events(order)).containsExactly(new PaymentAuthorized(order, paymentId, 12400, "INR"));
        webhook("AUTHORIZATION_SUCCEEDED", paymentId);   // the PSP's own webhook arriving afterwards changes nothing
        assertThat(events(order)).hasSize(1);
    }

    @Test
    void authUnknown_thePspNeverGotIt_failsSafely() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_5xx");
        UUID paymentId = paymentId(order);
        assertThat(status(order)).isEqualTo("AUTH_UNKNOWN");

        lookupNotFound(paymentId);
        resolver.resolveAll();

        assertThat(status(order)).isEqualTo("AUTH_FAILED");
        assertThat(events(order)).containsExactly(new PaymentAuthorizationFailed(order, "PSP_UNAVAILABLE"));
    }

    @Test
    void authUnknown_declinedAtThePsp_failsAsDeclined() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_5xx");
        UUID paymentId = paymentId(order);

        lookupAnswers(paymentId, "DECLINED");
        resolver.resolveAll();

        assertThat(events(order)).containsExactly(new PaymentAuthorizationFailed(order, "DECLINED"));
    }

    @Test
    void aLookupThatIsAGeneric404_orA5xx_changesNothing() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_5xx");
        UUID paymentId = paymentId(order);

        resolver.resolveAll();   // unstubbed: WireMock's own 404, which is not "no such authorization"
        PSP.stubFor(get(lookupUrl(paymentId)).willReturn(aResponse().withStatus(500)));
        resolver.resolveAll();

        assertThat(status(order)).isEqualTo("AUTH_UNKNOWN");
        assertThat(events(order)).isEmpty();
    }

    @Test
    void stillPendingAtThePsp_waitsForTheWebhook() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa");
        UUID paymentId = paymentId(order);

        lookupAnswers(paymentId, "PENDING");
        resolver.resolveAll();

        assertThat(status(order)).isEqualTo("AUTH_PENDING");
        assertThat(events(order)).isEmpty();
    }

    @Test
    void circuitBreaker_opensAfterRepeatedFailures_andThenTheAuthorizationIsNotAttempted() {
        for (int i = 0; i < 4; i++) {   // 3 attempts each: 12 failures > minimum 10 calls, 100% > 50%
            authorize(UUID.randomUUID(), "tok_5xx");
        }
        assertThat(breaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        UUID order = UUID.randomUUID();

        authorize(order, "tok_visa");

        UUID paymentId = paymentId(order);
        assertThat(status(order)).isEqualTo("AUTH_UNKNOWN");
        assertThat(attempts(paymentId)).isEmpty();
        PSP.verify(0, postRequestedFor(urlEqualTo("/v1/authorizations"))
                .withHeader("Idempotency-Key", equalTo(paymentId + ":AUTHORIZE")));
    }

    @Test
    void voidWhileTheAuthorizationIsUnknown_resolverFindsItAuthorized_voidsIt_andALateAuthorizationIsIgnored() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_slow");   // the PSP got it, we timed out
        UUID paymentId = paymentId(order);

        payments.voidPayment(envelope(order, new VoidPayment(order, "PAYMENT_TIMEOUT")), new VoidPayment(order, "PAYMENT_TIMEOUT"));

        assertThat(status(order)).isEqualTo("VOID_PENDING");
        PSP.verify(0, postRequestedFor(urlEqualTo("/v1/voids")));   // no PSP reference yet

        lookupAnswers(paymentId, "AUTHORIZED");
        resolver.resolveAll();

        assertThat(reference(order)).isEqualTo("psp_" + paymentId + ":AUTHORIZE");
        PSP.verify(1, postRequestedFor(urlEqualTo("/v1/voids")).withHeader("Idempotency-Key", equalTo(paymentId + ":VOID"))
                .withRequestBody(containing("psp_" + paymentId + ":AUTHORIZE")));
        webhook("AUTHORIZATION_SUCCEEDED", paymentId);   // racing in after the void: ignored
        webhook("VOID_SUCCEEDED", paymentId);

        assertThat(status(order)).isEqualTo("VOIDED");
        assertThat(events(order)).containsExactly(new PaymentVoided(order, paymentId));
    }

    @Test
    void voidPending_andThePspAlreadyVoided_resolverAppliesIt() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa");
        UUID paymentId = paymentId(order);
        payments.voidPayment(envelope(order, new VoidPayment(order, "X")), new VoidPayment(order, "X"));

        lookupAnswers(paymentId, "VOIDED");   // its webhook was lost
        resolver.resolveAll();

        assertThat(status(order)).isEqualTo("VOIDED");
        assertThat(events(order)).containsExactly(new PaymentVoided(order, paymentId));
    }

    @Test
    void voidAnswered404_onlyThePspsOwnCodeMeansNothingIsHeld() {
        UUID generic = UUID.randomUUID();
        authorize(generic, "tok_visa");
        PSP.stubFor(post(urlEqualTo("/v1/voids")).willReturn(aResponse().withStatus(404)));
        payments.voidPayment(envelope(generic, new VoidPayment(generic, "X")), new VoidPayment(generic, "X"));
        assertThat(status(generic)).isEqualTo("VOID_PENDING");

        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa");
        PSP.stubFor(post(urlEqualTo("/v1/voids")).willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/problem+json").withBody("{\"code\":\"AUTHORIZATION_NOT_FOUND\"}")));
        payments.voidPayment(envelope(order, new VoidPayment(order, "X")), new VoidPayment(order, "X"));

        assertThat(status(order)).isEqualTo("VOIDED");
        assertThat(events(order)).containsExactly(new PaymentVoided(order, paymentId(order)));
    }

    @Test
    void captureThatFailed_isSentAgainByTheResolver_withTheSameKey_andALostCaptureWebhookIsRecovered() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa");
        UUID paymentId = paymentId(order);
        webhook("AUTHORIZATION_SUCCEEDED", paymentId);
        PSP.stubFor(post(urlEqualTo("/v1/captures")).willReturn(aResponse().withStatus(503)));

        payments.capture(envelope(order, new CapturePayment(order)), new CapturePayment(order));

        assertThat(status(order)).isEqualTo("CAPTURE_PENDING");
        PSP.stubFor(post(urlEqualTo("/v1/captures")).willReturn(pending()));
        lookupAnswers(paymentId, "AUTHORIZED");
        resolver.resolveAll();
        PSP.verify(4, postRequestedFor(urlEqualTo("/v1/captures")).withHeader("Idempotency-Key", equalTo(paymentId + ":CAPTURE")));

        lookupAnswers(paymentId, "CAPTURED");   // captured, but the webhook never came
        resolver.resolveAll();

        assertThat(status(order)).isEqualTo("CAPTURED");
        assertThat(events(order)).containsExactly(new PaymentAuthorized(order, paymentId, 12400, "INR"),
                new PaymentCaptured(order, paymentId, 12400, "INR"));
        assertThat(jdbc.queryForObject("""
                select sum(case direction when 'DEBIT' then amount_minor else -amount_minor end)
                  from ledger_line l join journal_entry j on j.id = l.journal_entry_id where j.payment_id = ?
                """, Long.class, paymentId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from journal_entry where payment_id = ?", Integer.class, paymentId))
                .isEqualTo(1);
    }

    // --- helpers

    private CircuitBreaker breaker() {
        return breakers.circuitBreaker("psp");
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder accepted() {
        return aResponse().withStatus(202).withHeader("Content-Type", "application/json").withBody(ACCEPTED);
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder pending() {
        return aResponse().withStatus(202).withHeader("Content-Type", "application/json").withBody("{\"status\":\"PENDING\"}");
    }

    private void lookupAnswers(UUID paymentId, String pspStatus) {
        String key = paymentId + ":AUTHORIZE";
        PSP.stubFor(get(lookupUrl(paymentId)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"pspReference\":\"psp_" + key + "\",\"idempotencyKey\":\"" + key + "\",\"status\":\""
                        + pspStatus + "\",\"amountMinor\":12400,\"currency\":\"INR\"}")));
    }

    /** The client encodes the key as a URI variable, so the ':' may arrive as %3A; the PSP decodes either. */
    private static com.github.tomakehurst.wiremock.matching.UrlPattern lookupUrl(UUID paymentId) {
        return urlPathMatching("/v1/authorizations/" + paymentId + "(:|%3A)AUTHORIZE");
    }

    private void lookupNotFound(UUID paymentId) {
        PSP.stubFor(get(lookupUrl(paymentId)).willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/problem+json").withBody("{\"code\":\"AUTHORIZATION_NOT_FOUND\"}")));
    }

    private void authorize(UUID order, String token) {
        AuthorizePayment command = new AuthorizePayment(order, "cust-1", 12400, "INR", token, STORE, 9900, 2500);
        payments.authorize(envelope(order, command), command);
    }

    private EventEnvelope envelope(UUID order, Record payload) {
        return envelopes.wrap(payload, order.toString(), UUID.randomUUID(), UUID.randomUUID());
    }

    private void webhook(String type, UUID paymentId) {
        String key = paymentId + ":AUTHORIZE";
        byte[] body = MessagingJson.MAPPER.writeValueAsString(Map.of("pspEventId", "evt_" + UUID.randomUUID(), "type", type,
                "pspReference", "psp_" + key, "idempotencyKey", key, "amountMinor", 0, "currency", "INR"))
                .getBytes(StandardCharsets.UTF_8);
        int status = http.post().uri("/webhooks/psp").contentType(MediaType.APPLICATION_JSON)
                .header("X-PSP-Signature", sign(body)).body(body)
                .exchange((request, response) -> response.getStatusCode().value());
        assertThat(status).isEqualTo(200);
    }

    private static String sign(byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(TestInfrastructure.WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> attempts(UUID paymentId) {
        return jdbc.queryForList("select outcome || ':' || coalesce(http_status::text, 'null') from payment_attempt "
                + "where payment_id = ? and operation = 'AUTHORIZE' order by created_at, id", String.class, paymentId);
    }

    private UUID paymentId(UUID order) {
        return jdbc.queryForObject("select id from payment where order_id = ?", UUID.class, order);
    }

    private String status(UUID order) {
        return jdbc.queryForObject("select status from payment where order_id = ?", String.class, order);
    }

    private String reference(UUID order) {
        return jdbc.queryForObject("select psp_reference from payment where order_id = ?", String.class, order);
    }

    private List<Record> events(UUID order) {
        return jdbc.query("select payload::text from outbox where topic = 'payment.events' and message_key = ? order by seq",
                (rs, n) -> envelopes.payloadOf(MessagingJson.MAPPER.readValue(rs.getString(1), EventEnvelope.class)), order.toString());
    }
}
