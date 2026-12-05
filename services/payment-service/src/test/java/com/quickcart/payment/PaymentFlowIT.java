package com.quickcart.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.quickcart.payment.TestInfrastructure.PSP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import com.quickcart.contracts.AuthorizePayment;
import com.quickcart.contracts.CapturePayment;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.PaymentAuthorizationFailed;
import com.quickcart.contracts.PaymentAuthorized;
import com.quickcart.contracts.PaymentCaptured;
import com.quickcart.contracts.PaymentVoided;
import com.quickcart.contracts.Topics;
import com.quickcart.contracts.VoidPayment;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.web.test.TestTokens;
import com.quickcart.payment.application.PaymentService;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "quickcart.payment.webhook-secret=" + TestInfrastructure.WEBHOOK_SECRET)
@Import(TestInfrastructure.class)
class PaymentFlowIT {

    static final UUID STORE = UUID.fromString("01954a5e-0000-7000-8000-000000000001");

    @DynamicPropertySource
    static void psp(DynamicPropertyRegistry registry) {
        registry.add("quickcart.payment.psp-base-url", PSP::baseUrl);
    }

    @LocalServerPort
    int port;
    @Autowired
    PaymentService payments;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    TransactionTemplate transactions;
    @Autowired
    KafkaTemplate<String, String> kafka;

    RestClient http;

    @BeforeEach
    void setUp() {
        PSP.resetAll();
        String accepted = "{\"pspReference\":\"psp_{{request.headers.[Idempotency-Key]}}\",\"status\":\"PENDING\"}";
        PSP.stubFor(post(urlEqualTo("/v1/authorizations")).willReturn(aResponse().withStatus(202)
                .withHeader("Content-Type", "application/json").withBody(accepted)));
        PSP.stubFor(post(urlEqualTo("/v1/authorizations")).withRequestBody(containing("tok_reject")).atPriority(1)
                .willReturn(aResponse().withStatus(422).withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"code\":\"INVALID_TOKEN\"}")));
        PSP.stubFor(post(urlEqualTo("/v1/authorizations")).withRequestBody(containing("tok_5xx")).atPriority(1)
                .willReturn(aResponse().withStatus(503)));
        PSP.stubFor(post(urlEqualTo("/v1/captures")).willReturn(aResponse().withStatus(202)
                .withHeader("Content-Type", "application/json").withBody("{\"status\":\"PENDING\"}")));
        PSP.stubFor(post(urlEqualTo("/v1/voids")).willReturn(aResponse().withStatus(202)
                .withHeader("Content-Type", "application/json").withBody("{\"status\":\"PENDING\"}")));
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { }).build();
    }

    @Test
    void authorize_callsThePspWithAnIdempotencyKey_thenTheWebhookAuthorizes() {
        UUID order = UUID.randomUUID();
        EventEnvelope command = authorize(order, "tok_visa", 9900, 2500);

        UUID paymentId = paymentId(order);
        assertThat(status(order)).isEqualTo("AUTH_PENDING");
        assertThat(reference(order)).isEqualTo("psp_" + paymentId + ":AUTHORIZE");
        PSP.verify(1, postRequestedFor(urlEqualTo("/v1/authorizations"))
                .withHeader("Idempotency-Key", equalTo(paymentId + ":AUTHORIZE"))
                .withRequestBody(equalToJson("{\"amountMinor\":12400,\"currency\":\"INR\",\"token\":\"tok_visa\"}")));
        assertThat(jdbc.queryForObject("select outcome || ':' || http_status from payment_attempt where payment_id = ?",
                String.class, paymentId)).isEqualTo("ACCEPTED:202");

        assertThat(webhook("AUTHORIZATION_SUCCEEDED", order).status()).isEqualTo(200);

        assertThat(status(order)).isEqualTo("AUTHORIZED");
        assertThat(events(order)).containsExactly(new PaymentAuthorized(order, paymentId, 12400, "INR"));
        assertThat(jdbc.queryForObject("select payload->>'correlationId' from outbox where message_key = ?", String.class,
                order.toString())).isEqualTo(command.correlationId().toString());
    }

    @Test
    void declineWebhook_failsTheAuthorization() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_decline", 9900, 2500);

        webhook("AUTHORIZATION_DECLINED", order);

        assertThat(status(order)).isEqualTo("AUTH_FAILED");
        assertThat(events(order)).containsExactly(new PaymentAuthorizationFailed(order, "DECLINED"));
    }

    @Test
    void pspRejectingTheRequest_failsAtOnce() {
        UUID order = UUID.randomUUID();

        authorize(order, "tok_reject", 9900, 2500);

        assertThat(status(order)).isEqualTo("AUTH_FAILED");
        assertThat(events(order)).containsExactly(new PaymentAuthorizationFailed(order, "PSP_REJECTED"));
    }

    @Test
    void pspUnavailable_leavesTheOutcomeUnknown_andAnnouncesNothing() {
        UUID order = UUID.randomUUID();

        authorize(order, "tok_5xx", 9900, 2500);

        assertThat(status(order)).isEqualTo("AUTH_UNKNOWN");
        assertThat(events(order)).isEmpty();
    }

    @Test
    void duplicateWebhook_appliesOnce_andEmitsOneEvent() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa", 9900, 2500);
        String eventId = "evt_" + UUID.randomUUID();

        assertThat(webhook(eventId, "AUTHORIZATION_SUCCEEDED", order).status()).isEqualTo(200);
        assertThat(webhook(eventId, "AUTHORIZATION_SUCCEEDED", order).status()).isEqualTo(200);

        assertThat(events(order)).hasSize(1);
        assertThat(jdbc.queryForObject("select version from payment where order_id = ?", Long.class, order)).isEqualTo(1);
    }

    @Test
    void badOrMissingSignature_is401_andChangesNothing() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa", 9900, 2500);
        byte[] body = webhookBody("evt_" + UUID.randomUUID(), "AUTHORIZATION_SUCCEEDED", order);

        assertThat(send(body, sign(body, "wrong-secret")).status()).isEqualTo(401);
        assertThat(send(body, null).status()).isEqualTo(401);
        byte[] tampered = new String(body, StandardCharsets.UTF_8).replace("AUTHORIZATION_SUCCEEDED", "AUTHORIZATION_DECLINED")
                .getBytes(StandardCharsets.UTF_8);
        assertThat(send(tampered, sign(body, TestInfrastructure.WEBHOOK_SECRET)).status()).isEqualTo(401);

        assertThat(status(order)).isEqualTo("AUTH_PENDING");
    }

    @Test
    void webhookForAnUnknownPayment_is404_soThePspRetries_andIsNotMarkedReceived() {
        String eventId = "evt_" + UUID.randomUUID();
        String body = "{\"pspEventId\":\"%s\",\"type\":\"AUTHORIZATION_SUCCEEDED\",\"pspReference\":\"psp_x\",\"idempotencyKey\":\"%s:AUTHORIZE\"}"
                .formatted(eventId, UUID.randomUUID());
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);

        assertThat(send(bytes, sign(bytes, TestInfrastructure.WEBHOOK_SECRET)).status()).isEqualTo(404);
        assertThat(jdbc.queryForObject("select count(*) from psp_webhook_event where psp_event_id = ?", Integer.class, eventId)).isZero();
    }

    @Test
    void redeliveredAuthorizePayment_doesNotCallThePspAgain_andReemitsTheOutcomeOnceKnown() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa", 9900, 2500);
        authorize(order, "tok_visa", 9900, 2500);
        PSP.verify(1, postRequestedFor(urlEqualTo("/v1/authorizations")));
        assertThat(events(order)).isEmpty();   // outcome not known yet: nothing to re-emit

        webhook("AUTHORIZATION_SUCCEEDED", order);
        authorize(order, "tok_visa", 9900, 2500);

        assertThat(events(order)).hasSize(2).allMatch(PaymentAuthorized.class::isInstance);
        PSP.verify(1, postRequestedFor(urlEqualTo("/v1/authorizations")));
    }

    @Test
    void capture_postsABalancedJournal_withCommissionFlooredAndRemainderToTheMerchant() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa", 9999, 2500);
        webhook("AUTHORIZATION_SUCCEEDED", order);
        UUID paymentId = paymentId(order);

        payments.capture(envelope(order, new CapturePayment(order)), new CapturePayment(order));

        assertThat(status(order)).isEqualTo("CAPTURE_PENDING");
        PSP.verify(1, postRequestedFor(urlEqualTo("/v1/captures")).withHeader("Idempotency-Key", equalTo(paymentId + ":CAPTURE"))
                .withRequestBody(equalToJson("{\"pspReference\":\"psp_" + paymentId + ":AUTHORIZE\"}")));

        webhook("CAPTURE_SUCCEEDED", order);

        assertThat(status(order)).isEqualTo("CAPTURED");
        assertThat(jdbc.queryForList("""
                select l.account_code || ' ' || l.direction || ' ' || l.amount_minor
                  from ledger_line l join journal_entry j on j.id = l.journal_entry_id
                 where j.payment_id = ? order by l.id""", String.class, paymentId)).containsExactly(
                "PSP_CLEARING DEBIT 12499",
                "MERCHANT_PAYABLE:" + STORE + " CREDIT 9000",
                "PLATFORM_COMMISSION CREDIT 999",
                "DELIVERY_FEE_REVENUE CREDIT 2500");
        assertThat(events(order).getLast()).isEqualTo(new PaymentCaptured(order, paymentId, 12499, "INR"));
        Map<String, Object> balances = http.get().uri("/admin/ledger/balances").header("Authorization", TestTokens.ops())
                .retrieve().body(Map.class);
        assertThat(balances).containsEntry("balanced", true);
    }

    @Test
    void readApi_ownerAndOpsOnly_adminNeedsOps() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa", 9900, 2500);           // customer "cust-1"

        assertThat(httpStatus("/payments/" + order, TestTokens.customer("cust-1"))).isEqualTo(200);
        assertThat(httpStatus("/payments/" + order, TestTokens.ops())).isEqualTo(200);
        assertThat(httpStatus("/payments/" + order, TestTokens.customer("cust-2"))).isEqualTo(404);   // not 403: no probing
        assertThat(httpStatus("/payments/" + order, null)).isEqualTo(401);
        assertThat(httpStatus("/admin/ledger/balances", TestTokens.customer("cust-1"))).isEqualTo(403);
        assertThat(httpStatus("/admin/ledger/balances", null)).isEqualTo(401);
    }

    private int httpStatus(String uri, String authorization) {
        return http.get().uri(uri).headers(h -> {
            if (authorization != null) {
                h.add("Authorization", authorization);
            }
        }).exchange((request, response) -> response.getStatusCode().value());
    }

    @Test
    void voidBeforeTheAuthorizationResolves_endsVoided_andALateAuthorizationIsIgnored() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa", 9900, 2500);
        UUID paymentId = paymentId(order);

        payments.voidPayment(envelope(order, new VoidPayment(order, "PAYMENT_TIMEOUT")), new VoidPayment(order, "PAYMENT_TIMEOUT"));

        assertThat(status(order)).isEqualTo("VOID_PENDING");
        PSP.verify(1, postRequestedFor(urlEqualTo("/v1/voids")).withHeader("Idempotency-Key", equalTo(paymentId + ":VOID")));
        webhook("VOID_SUCCEEDED", order);
        webhook("AUTHORIZATION_SUCCEEDED", order);   // a PSP that announced the authorization anyway

        assertThat(status(order)).isEqualTo("VOIDED");
        assertThat(events(order)).containsExactly(new PaymentVoided(order, paymentId));
    }

    @Test
    void declineWhileAVoidIsPending_endsVoided() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa", 9900, 2500);
        payments.voidPayment(envelope(order, new VoidPayment(order, "x")), new VoidPayment(order, "x"));

        webhook("AUTHORIZATION_DECLINED", order);

        assertThat(status(order)).isEqualTo("VOIDED");
        assertThat(events(order)).containsExactly(new PaymentVoided(order, paymentId(order)));
    }

    @Test
    void voidWithoutAPayment_orAfterAFailure_isAcknowledgedAtOnce() {
        UUID never = UUID.randomUUID();
        UUID failed = UUID.randomUUID();
        authorize(failed, "tok_reject", 9900, 2500);

        payments.voidPayment(envelope(never, new VoidPayment(never, "x")), new VoidPayment(never, "x"));
        payments.voidPayment(envelope(failed, new VoidPayment(failed, "x")), new VoidPayment(failed, "x"));

        assertThat(events(never)).containsExactly(new PaymentVoided(never, null));
        assertThat(events(failed).getLast()).isEqualTo(new PaymentVoided(failed, paymentId(failed)));
        PSP.verify(0, postRequestedFor(urlEqualTo("/v1/voids")));
    }

    @Test
    void theDatabaseRejectsAnUnbalancedJournal_andLedgerRowsCannotChange() {
        UUID order = UUID.randomUUID();
        authorize(order, "tok_visa", 9900, 2500);
        UUID paymentId = paymentId(order);
        UUID entry = UUID.randomUUID();

        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
            jdbc.update("insert into journal_entry (id, payment_id, description) values (?, ?, 'bad')", entry, paymentId);
            jdbc.update("insert into ledger_line (journal_entry_id, account_code, direction, amount_minor) values (?, 'PSP_CLEARING', 'DEBIT', 100)", entry);
            jdbc.update("insert into ledger_line (journal_entry_id, account_code, direction, amount_minor) values (?, 'PLATFORM_COMMISSION', 'CREDIT', 99)", entry);
        })).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .rootCause().hasMessageContaining("unbalanced");
        assertThat(jdbc.queryForObject("select count(*) from journal_entry where id = ?", Integer.class, entry)).isZero();

        webhook("AUTHORIZATION_SUCCEEDED", order);
        payments.capture(envelope(order, new CapturePayment(order)), new CapturePayment(order));
        webhook("CAPTURE_SUCCEEDED", order);
        assertThatThrownBy(() -> jdbc.update("update ledger_line set amount_minor = 1 where account_code = 'PSP_CLEARING'"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .rootCause().hasMessageContaining("append-only");
    }

    @Test
    void authorizePaymentFromKafka_reachesThePsp() {
        UUID order = UUID.randomUUID();
        AuthorizePayment command = new AuthorizePayment(order, "cust-1", 12400, "INR", "tok_visa", STORE, 9900, 2500);
        EventEnvelope envelope = envelope(order, command);

        kafka.send(Topics.PAYMENT_COMMANDS, order.toString(), MessagingJson.MAPPER.writeValueAsString(envelope)).join();

        await().atMost(Duration.ofSeconds(30)).until(() ->
                jdbc.queryForObject("select count(*) from payment where order_id = ? and psp_reference is not null", Integer.class, order) == 1);
    }

    // --- helpers

    record Response(int status) {
    }

    private EventEnvelope authorize(UUID order, String token, long subtotal, long fee) {
        AuthorizePayment command = new AuthorizePayment(order, "cust-1", subtotal + fee, "INR", token, STORE, subtotal, fee);
        EventEnvelope envelope = envelope(order, command);
        payments.authorize(envelope, command);
        return envelope;
    }

    private EventEnvelope envelope(UUID order, Record payload) {
        return envelopes.wrap(payload, order.toString(), UUID.randomUUID(), UUID.randomUUID());
    }

    private Response webhook(String type, UUID order) {
        return webhook("evt_" + UUID.randomUUID(), type, order);
    }

    private Response webhook(String eventId, String type, UUID order) {
        byte[] body = webhookBody(eventId, type, order);
        return send(body, sign(body, TestInfrastructure.WEBHOOK_SECRET));
    }

    private byte[] webhookBody(String eventId, String type, UUID order) {
        UUID paymentId = paymentId(order);
        return MessagingJson.MAPPER.writeValueAsString(Map.of("pspEventId", eventId, "type", type,
                "pspReference", "psp_" + paymentId + ":AUTHORIZE", "idempotencyKey", paymentId + ":AUTHORIZE",
                "amountMinor", 0, "currency", "INR")).getBytes(StandardCharsets.UTF_8);
    }

    private Response send(byte[] body, String signature) {
        return http.post().uri("/webhooks/psp").contentType(MediaType.APPLICATION_JSON)
                .headers(h -> { if (signature != null) h.add("X-PSP-Signature", signature); })
                .body(body)
                .exchange((request, response) -> new Response(response.getStatusCode().value()));
    }

    static String sign(byte[] body, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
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
