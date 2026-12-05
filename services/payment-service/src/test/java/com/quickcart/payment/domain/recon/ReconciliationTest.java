package com.quickcart.payment.domain.recon;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.quickcart.payment.domain.recon.Reconciliation.Kind;
import com.quickcart.payment.domain.recon.Reconciliation.LedgerCapture;
import com.quickcart.payment.domain.recon.Reconciliation.SettlementLine;
import com.quickcart.payment.domain.recon.Reconciliation.Status;

class ReconciliationTest {

    static final LocalDate DAY = LocalDate.parse("2026-03-10");
    static final Instant NOON = Instant.parse("2026-03-10T12:00:00Z");

    static SettlementLine psp(String ref, long amount) {
        return new SettlementLine(ref, amount, "INR", NOON);
    }

    static LedgerCapture ours(String ref, long amount) {
        return new LedgerCapture(UUID.randomUUID(), UUID.randomUUID(), ref, "CAPTURED", "INR", amount, NOON);
    }

    @Test
    void sameReferenceAndAmount_isMatched_andTheRunIsClean() {
        var result = Reconciliation.compare(DAY, List.of(psp("r1", 100)), Set.of(), Map.of("r1", ours("r1", 100)),
                List.of(ours("r1", 100)));
        assertThat(result.matched()).isEqualTo(1);
        assertThat(result.discrepancies()).isEmpty();
        assertThat(result.status()).isEqualTo(Status.CLEAN);
    }

    @Test
    void settledButUnknownToUs_isMissingInLedger() {
        var result = Reconciliation.compare(DAY, List.of(psp("r1", 100)), Set.of(), Map.of(), List.of());
        assertThat(result.discrepancies()).singleElement().satisfies(item -> {
            assertThat(item.kind()).isEqualTo(Kind.MISSING_IN_LEDGER);
            assertThat(item.paymentId()).isNull();
            assertThat(item.pspAmountMinor()).isEqualTo(100);
        });
        assertThat(result.status()).isEqualTo(Status.DISCREPANCIES);
    }

    @Test
    void settledButNotJournaled_isMissingInLedger_withOurStatus() {
        var pending = new LedgerCapture(UUID.randomUUID(), UUID.randomUUID(), "r1", "CAPTURE_PENDING", "INR", null, null);
        var result = Reconciliation.compare(DAY, List.of(psp("r1", 100)), Set.of(), Map.of("r1", pending), List.of());
        assertThat(result.discrepancies()).singleElement().satisfies(item -> {
            assertThat(item.kind()).isEqualTo(Kind.MISSING_IN_LEDGER);
            assertThat(item.paymentId()).isEqualTo(pending.paymentId());
            assertThat(item.detail()).contains("CAPTURE_PENDING");
        });
    }

    @Test
    void differentAmountOrCurrency_isAmountMismatch() {
        var wrongCurrency = new LedgerCapture(UUID.randomUUID(), UUID.randomUUID(), "r2", "CAPTURED", "USD", 100L, NOON);
        var result = Reconciliation.compare(DAY, List.of(psp("r1", 101), psp("r2", 100)), Set.of(),
                Map.of("r1", ours("r1", 100), "r2", wrongCurrency), List.of());
        assertThat(result.discrepancies()).extracting(Reconciliation.Item::kind)
                .containsExactly(Kind.AMOUNT_MISMATCH, Kind.AMOUNT_MISMATCH);
        assertThat(result.discrepancies().get(0).pspAmountMinor()).isEqualTo(101);
        assertThat(result.discrepancies().get(0).ledgerAmountMinor()).isEqualTo(100);
        assertThat(result.matched()).isZero();
    }

    @Test
    void journaledButNotSettled_isMissingInPsp() {
        var result = Reconciliation.compare(DAY, List.of(), Set.of(), Map.of(), List.of(ours("r3", 300)));
        assertThat(result.discrepancies()).singleElement().satisfies(item -> {
            assertThat(item.kind()).isEqualTo(Kind.MISSING_IN_PSP);
            assertThat(item.ledgerAmountMinor()).isEqualTo(300);
        });
    }

    /** PSP captured at 23:59:59 on day D-1, our webhook landed at 00:00:01 on D: it belongs to D-1's run. */
    @Test
    void journaledToday_butSettledTheDayBefore_isNotADiscrepancy() {
        var result = Reconciliation.compare(DAY, List.of(), Set.of("r4"), Map.of(), List.of(ours("r4", 400)));
        assertThat(result.discrepancies()).isEmpty();
        assertThat(result.matched()).isZero();
    }

    @Test
    void everyKindAtOnce_isCountedPerKind() {
        var result = Reconciliation.compare(DAY, List.of(psp("ok", 1), psp("diff", 2), psp("ghost", 3)), Set.of(),
                Map.of("ok", ours("ok", 1), "diff", ours("diff", 3)), List.of(ours("ok", 1), ours("diff", 3), ours("lost", 9)));
        assertThat(result.matched()).isEqualTo(1);
        assertThat(result.count(Kind.AMOUNT_MISMATCH)).isEqualTo(1);
        assertThat(result.count(Kind.MISSING_IN_LEDGER)).isEqualTo(1);
        assertThat(result.count(Kind.MISSING_IN_PSP)).isEqualTo(1);
    }
}
