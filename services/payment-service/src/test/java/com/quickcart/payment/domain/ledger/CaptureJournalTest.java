package com.quickcart.payment.domain.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import java.util.random.RandomGenerator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.quickcart.payment.domain.Payment;
import com.quickcart.payment.domain.PaymentStatus;

class CaptureJournalTest {

    static final UUID STORE = UUID.fromString("01954a5e-0000-7000-8000-000000000001");

    @ParameterizedTest(name = "subtotal {0} at {1} bps → commission {2}")
    @CsvSource({
            "10000, 1000, 1000",   // exact
            "9999,  1000, 999",    // 999.9 floors to 999; the 0.9 paisa stays with the merchant
            "1,     1000, 0",      // below one paisa: no commission line at all
            "19,    1000, 1",
            "0,     1000, 0",
            "12345, 0,    0",
            "12345, 10000, 12345"})
    void commission_isFlooredToThePaisa(long subtotal, int bps, long expected) {
        assertThat(CaptureJournal.commission(subtotal, bps)).isEqualTo(expected);
    }

    @Test
    void captureEntry_hasTheFourLinesOfTheSpec() {
        JournalEntry entry = CaptureJournal.forCapture(UUID.randomUUID(), payment(9999, 2500), 1000);

        assertThat(entry.lines()).containsExactly(
                new LedgerLine("PSP_CLEARING", Direction.DEBIT, 12499),
                new LedgerLine("MERCHANT_PAYABLE:" + STORE, Direction.CREDIT, 9000),
                new LedgerLine("PLATFORM_COMMISSION", Direction.CREDIT, 999),
                new LedgerLine("DELIVERY_FEE_REVENUE", Direction.CREDIT, 2500));
    }

    @Test
    void zeroAmountLines_areOmitted() {
        JournalEntry entry = CaptureJournal.forCapture(UUID.randomUUID(), payment(5, 0), 1000);

        assertThat(entry.lines()).extracting(LedgerLine::accountCode).containsExactly("PSP_CLEARING", "MERCHANT_PAYABLE:" + STORE);
    }

    /** Property: whatever the amounts and rate, the entry balances and nothing is negative. */
    @Test
    void everyCaptureEntry_balances() {
        RandomGenerator random = RandomGenerator.of("L64X128MixRandom");
        for (int i = 0; i < 10_000; i++) {
            long subtotal = random.nextLong(0, 10_000_000);
            long fee = random.nextLong(subtotal == 0 ? 1 : 0, 10_000);
            int bps = random.nextInt(0, 10_001);
            JournalEntry entry = CaptureJournal.forCapture(UUID.randomUUID(), payment(subtotal, fee), bps);
            long credits = entry.lines().stream().filter(l -> l.direction() == Direction.CREDIT).mapToLong(LedgerLine::amountMinor).sum();
            assertThat(credits).isEqualTo(entry.totalDebits()).isEqualTo(subtotal + fee);
        }
    }

    @Test
    void unbalancedEntries_cannotBeConstructed() {
        assertThatThrownBy(() -> new JournalEntry(UUID.randomUUID(), UUID.randomUUID(), "x", List.of(
                new LedgerLine("A", Direction.DEBIT, 100), new LedgerLine("B", Direction.CREDIT, 99))))
                .isInstanceOf(UnbalancedJournalException.class);
        assertThatThrownBy(() -> new JournalEntry(UUID.randomUUID(), UUID.randomUUID(), "x", List.of(
                new LedgerLine("A", Direction.DEBIT, 100)))).isInstanceOf(UnbalancedJournalException.class);
        assertThatThrownBy(() -> new LedgerLine("A", Direction.DEBIT, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CaptureJournal.forCapture(UUID.randomUUID(),
                new Payment(UUID.randomUUID(), UUID.randomUUID(), "c", STORE, 100, 50, 40, "INR", PaymentStatus.CAPTURED, "r", null, null), 1000))
                .isInstanceOf(UnbalancedJournalException.class);
    }

    static Payment payment(long subtotal, long fee) {
        return new Payment(UUID.randomUUID(), UUID.randomUUID(), "cust", STORE, subtotal + fee, subtotal, fee, "INR",
                PaymentStatus.CAPTURED, "psp_1", null, null);
    }
}
