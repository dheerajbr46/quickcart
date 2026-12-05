package com.quickcart.payment.domain.recon;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure comparison of the PSP's settlement for one UTC day with our ledger. No I/O, so every case is unit-tested.
 *
 * <ul>
 * <li>Every settled item is looked up by PSP reference in the whole ledger (any date): MATCHED, AMOUNT_MISMATCH
 * (amount or currency differs), or MISSING_IN_LEDGER (no payment, or a payment with no capture journal, e.g. stuck
 * in CAPTURE_PENDING).</li>
 * <li>Every capture we journaled that day and the PSP did not settle that day is MISSING_IN_PSP, unless the PSP
 * settled it the day before: the PSP captures before we hear about it (webhook), so a capture just before midnight
 * at the PSP can be journaled just after midnight here. That one was already matched by the previous day's run.</li>
 * </ul>
 */
public final class Reconciliation {

    public enum Kind { MATCHED, MISSING_IN_LEDGER, MISSING_IN_PSP, AMOUNT_MISMATCH }

    public enum Status { CLEAN, DISCREPANCIES }

    /** One line of the PSP settlement. */
    public record SettlementLine(String pspReference, long amountMinor, String currency, Instant capturedAt) {
    }

    /**
     * Our side of one payment. {@code capturedAt} and {@code ledgerAmountMinor} come from the capture journal (the
     * PSP_CLEARING debit); both are null when nothing was journaled.
     */
    public record LedgerCapture(UUID paymentId, UUID orderId, String pspReference, String status, String currency,
            Long ledgerAmountMinor, Instant capturedAt) {
    }

    public record Item(Kind kind, String pspReference, UUID paymentId, UUID orderId, Long pspAmountMinor,
            Long ledgerAmountMinor, String currency, String detail) {
    }

    public record Result(LocalDate date, int matched, List<Item> discrepancies) {
        public long count(Kind kind) {
            return discrepancies.stream().filter(item -> item.kind() == kind).count();
        }

        public Status status() {
            return discrepancies.isEmpty() ? Status.CLEAN : Status.DISCREPANCIES;
        }
    }

    private Reconciliation() {
    }

    /**
     * @param settled            the PSP settlement for {@code date}
     * @param settledDayBefore   references the PSP settled on {@code date - 1}
     * @param byReference        our payments for the references in {@code settled} (missing key: no such payment)
     * @param journaledOnDate    our captures whose journal entry was written on {@code date} (UTC)
     */
    public static Result compare(LocalDate date, List<SettlementLine> settled, Set<String> settledDayBefore,
            Map<String, LedgerCapture> byReference, List<LedgerCapture> journaledOnDate) {
        int matched = 0;
        List<Item> discrepancies = new ArrayList<>();
        Set<String> settledToday = new HashSet<>();
        for (SettlementLine line : settled) {
            settledToday.add(line.pspReference());
            LedgerCapture ours = byReference.get(line.pspReference());
            if (ours == null) {
                discrepancies.add(new Item(Kind.MISSING_IN_LEDGER, line.pspReference(), null, null, line.amountMinor(), null,
                        line.currency(), "the PSP settled a capture we have no payment for"));
            } else if (ours.capturedAt() == null || ours.ledgerAmountMinor() == null) {
                discrepancies.add(new Item(Kind.MISSING_IN_LEDGER, line.pspReference(), ours.paymentId(), ours.orderId(),
                        line.amountMinor(), null, line.currency(),
                        "payment is " + ours.status() + " with no capture in the ledger"));
            } else if (ours.ledgerAmountMinor().longValue() != line.amountMinor() || !ours.currency().equals(line.currency())) {
                discrepancies.add(new Item(Kind.AMOUNT_MISMATCH, line.pspReference(), ours.paymentId(), ours.orderId(),
                        line.amountMinor(), ours.ledgerAmountMinor(), line.currency(),
                        "PSP " + line.amountMinor() + " " + line.currency() + ", ledger " + ours.ledgerAmountMinor() + " "
                                + ours.currency()));
            } else {
                matched++;
            }
        }
        for (LedgerCapture ours : journaledOnDate) {
            if (ours.pspReference() == null || settledToday.contains(ours.pspReference())
                    || settledDayBefore.contains(ours.pspReference())) {
                continue;
            }
            discrepancies.add(new Item(Kind.MISSING_IN_PSP, ours.pspReference(), ours.paymentId(), ours.orderId(), null,
                    ours.ledgerAmountMinor(), ours.currency(), "captured in our ledger on " + utcDate(ours.capturedAt())
                            + " but not in the PSP settlement for " + date.minusDays(1) + " or " + date));
        }
        return new Result(date, matched, List.copyOf(discrepancies));
    }

    private static LocalDate utcDate(Instant at) {
        return at.atZone(ZoneOffset.UTC).toLocalDate();
    }
}
