package com.quickcart.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.quickcart.payment.TestInfrastructure.PSP;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import com.quickcart.web.test.TestTokens;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Reconciliation against a stubbed PSP settlement. Each test uses its own past date, so captures made by other
 * tests (journaled "today") never show up in these runs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "quickcart.payment.webhook-secret=" + TestInfrastructure.WEBHOOK_SECRET)
@Import(TestInfrastructure.class)
class ReconciliationIT {

    static final UUID STORE = UUID.fromString("01954a5e-0000-7000-8000-000000000001");

    @DynamicPropertySource
    static void psp(DynamicPropertyRegistry registry) {
        registry.add("quickcart.payment.psp-base-url", PSP::baseUrl);
    }

    @LocalServerPort
    int port;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    TransactionTemplate transactions;
    @Autowired
    MeterRegistry meters;

    RestClient http;

    @BeforeEach
    void setUp() {
        PSP.resetAll();
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { }).build();
    }

    @Test
    void everyKindOfDiscrepancy_isReported_stored_andExposedAsAMetric() {
        LocalDate day = LocalDate.parse("2026-03-10");
        String tag = UUID.randomUUID().toString().substring(0, 8);
        String matched = "psp_ok_" + tag, mismatch = "psp_diff_" + tag, lost = "psp_lost_" + tag,
                late = "psp_late_" + tag, ghost = "psp_ghost_" + tag, pending = "psp_pending_" + tag;
        UUID mismatchPayment = captured(mismatch, 5000, Instant.parse("2026-03-10T09:00:00Z"));
        captured(matched, 10000, Instant.parse("2026-03-10T10:00:00Z"));
        captured(lost, 7000, Instant.parse("2026-03-10T11:00:00Z"));
        captured(late, 3000, Instant.parse("2026-03-10T00:00:05Z"));   // PSP captured it on the 9th, 23:59:58
        payment(pending, 2000, "CAPTURE_PENDING");
        settlement("2026-03-10", item(matched, 10000), item(mismatch, 5100), item(ghost, 900), item(pending, 2000));
        settlement("2026-03-09", item(late, 3000));

        Map<String, Object> report = run(day, TestTokens.ops());

        assertThat(report).containsEntry("status", "DISCREPANCIES").containsEntry("matched", 1)
                .containsEntry("missingInLedger", 2).containsEntry("missingInPsp", 1).containsEntry("amountMismatch", 1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) report.get("discrepancies");
        assertThat(items).extracting(i -> i.get("kind") + ":" + i.get("pspReference")).containsExactlyInAnyOrder(
                "AMOUNT_MISMATCH:" + mismatch, "MISSING_IN_LEDGER:" + ghost, "MISSING_IN_LEDGER:" + pending,
                "MISSING_IN_PSP:" + lost);
        assertThat(items).filteredOn(i -> mismatch.equals(i.get("pspReference"))).singleElement().satisfies(i -> {
            assertThat(i).containsEntry("pspAmountMinor", 5100).containsEntry("ledgerAmountMinor", 5000)
                    .containsEntry("paymentId", mismatchPayment.toString());
        });

        assertThat(jdbc.queryForMap("select status, matched, missing_in_ledger, missing_in_psp, amount_mismatch, "
                + "jsonb_array_length(report) as items from reconciliation_run where settlement_date = ?", day))
                .containsEntry("status", "DISCREPANCIES").containsEntry("matched", 1).containsEntry("missing_in_ledger", 2)
                .containsEntry("missing_in_psp", 1).containsEntry("amount_mismatch", 1).containsEntry("items", 4);
        assertThat(gauge("MISSING_IN_LEDGER")).isEqualTo(2);
        assertThat(gauge("MISSING_IN_PSP")).isEqualTo(1);
        assertThat(gauge("AMOUNT_MISMATCH")).isEqualTo(1);

        Map<String, Object> stored = http.get().uri("/admin/reconciliation/{d}", day).header("Authorization", TestTokens.ops())
                .retrieve().body(new ParameterizedTypeReference<>() { });
        assertThat(stored).containsEntry("status", "DISCREPANCIES").containsEntry("missingInLedger", 2);
        assertThat((List<?>) stored.get("discrepancies")).hasSize(4);
        // Reconciliation only reports: it never touches payments.
        assertThat(jdbc.queryForObject("select status from payment where psp_reference = ?", String.class, pending))
                .isEqualTo("CAPTURE_PENDING");
    }

    @Test
    void reRunningADay_replacesItsResult() {
        LocalDate day = LocalDate.parse("2026-03-12");
        String ref = "psp_rerun_" + UUID.randomUUID();
        captured(ref, 4200, Instant.parse("2026-03-12T08:00:00Z"));
        settlement("2026-03-12");
        settlement("2026-03-11");
        assertThat(run(day, TestTokens.ops())).containsEntry("status", "DISCREPANCIES").containsEntry("missingInPsp", 1);
        assertThat(gauge("MISSING_IN_PSP")).isEqualTo(1);

        settlement("2026-03-12", item(ref, 4200));   // the PSP's late file arrives
        assertThat(run(day, TestTokens.ops())).containsEntry("status", "CLEAN").containsEntry("matched", 1);

        assertThat(jdbc.queryForObject("select count(*) from reconciliation_run where settlement_date = ?", Integer.class, day))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from reconciliation_run where settlement_date = ?", String.class, day))
                .isEqualTo("CLEAN");
        assertThat(jdbc.queryForObject("select updated_at > created_at from reconciliation_run where settlement_date = ?",
                Boolean.class, day)).isTrue();
        assertThat(gauge("MISSING_IN_PSP")).isZero();
    }

    @Test
    void pspDown_is503_andNothingIsStored() {
        LocalDate day = LocalDate.parse("2026-03-14");
        PSP.stubFor(get(urlPathEqualTo("/v1/settlements")).willReturn(aResponse().withStatus(500)));

        var response = http.post().uri("/admin/reconciliation?date={d}", day).header("Authorization", TestTokens.ops())
                .retrieve().toEntity(new ParameterizedTypeReference<Map<String, Object>>() { });

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).containsEntry("code", "PSP_UNAVAILABLE");
        assertThat(jdbc.queryForObject("select count(*) from reconciliation_run where settlement_date = ?", Integer.class, day))
                .isZero();
    }

    @Test
    void api_isOpsOnly_rejectsFutureDates_and404sAnUnknownRun() {
        assertThat(status("POST", "/admin/reconciliation?date=2026-03-10", TestTokens.customer("cust-1"))).isEqualTo(403);
        assertThat(status("POST", "/admin/reconciliation?date=2026-03-10", null)).isEqualTo(401);
        assertThat(status("POST", "/admin/reconciliation?date=" + LocalDate.now().plusDays(2), TestTokens.ops())).isEqualTo(400);
        assertThat(status("POST", "/admin/reconciliation?date=yesterday", TestTokens.ops())).isEqualTo(400);
        assertThat(status("GET", "/admin/reconciliation/1999-01-01", TestTokens.ops())).isEqualTo(404);
    }

    // ---- helpers ----

    private Map<String, Object> run(LocalDate day, String token) {
        var response = http.post().uri("/admin/reconciliation?date={d}", day).header("Authorization", token).retrieve()
                .toEntity(new ParameterizedTypeReference<Map<String, Object>>() { });
        assertThat(response.getStatusCode().value()).as("%s", response.getBody()).isEqualTo(200);
        return response.getBody();
    }

    private int status(String method, String path, String token) {
        var request = http.method(org.springframework.http.HttpMethod.valueOf(method)).uri(path);
        if (token != null) {
            request = request.header("Authorization", token);
        }
        return request.retrieve().toBodilessEntity().getStatusCode().value();
    }

    private double gauge(String kind) {
        return meters.get("quickcart.recon.discrepancies").tag("kind", kind).gauge().value();
    }

    private UUID payment(String reference, long amount, String status) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into payment (id, order_id, customer_id, store_id, amount_minor, items_subtotal_minor,
                                     delivery_fee_minor, currency, status, psp_reference)
                values (?, ?, 'cust-1', ?, ?, ?, 0, 'INR', ?, ?)""", id, UUID.randomUUID(), STORE, amount, amount, status, reference);
        return id;
    }

    /** A CAPTURED payment with its (balanced) capture journal written at {@code at}. */
    private UUID captured(String reference, long amount, Instant at) {
        return transactions.execute(tx -> {
            UUID payment = payment(reference, amount, "CAPTURED");
            UUID entry = UUID.randomUUID();
            jdbc.update("insert into journal_entry (id, payment_id, description, created_at) values (?, ?, 'capture', ?)",
                    entry, payment, Timestamp.from(at));
            jdbc.update("insert into ledger_line (journal_entry_id, account_code, direction, amount_minor) values (?, 'PSP_CLEARING', 'DEBIT', ?)",
                    entry, amount);
            jdbc.update("insert into ledger_line (journal_entry_id, account_code, direction, amount_minor) values (?, 'PLATFORM_COMMISSION', 'CREDIT', ?)",
                    entry, amount);
            return payment;
        });
    }

    private static String item(String reference, long amount) {
        return """
                {"pspReference":"%s","idempotencyKey":"k","amountMinor":%d,"currency":"INR","capturedAt":"2026-03-10T12:00:00Z"}"""
                .formatted(reference, amount);
    }

    private static void settlement(String date, String... items) {
        PSP.stubFor(get(urlPathEqualTo("/v1/settlements")).withQueryParam("date", equalTo(date))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("[" + String.join(",", items) + "]")));
    }
}
