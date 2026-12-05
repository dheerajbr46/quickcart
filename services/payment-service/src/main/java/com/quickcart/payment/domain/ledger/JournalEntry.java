package com.quickcart.payment.domain.ledger;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** A balanced set of ledger lines. It cannot be constructed unbalanced (the DB checks it again at commit). */
public record JournalEntry(UUID id, UUID paymentId, String description, List<LedgerLine> lines) {

    public JournalEntry {
        Objects.requireNonNull(id);
        Objects.requireNonNull(paymentId);
        lines = List.copyOf(lines);
        if (lines.size() < 2) {
            throw new UnbalancedJournalException("A journal entry needs at least two lines");
        }
        long debits = total(lines, Direction.DEBIT);
        long credits = total(lines, Direction.CREDIT);
        if (debits != credits) {
            throw new UnbalancedJournalException("Debits " + debits + " != credits " + credits);
        }
    }

    public long totalDebits() {
        return total(lines, Direction.DEBIT);
    }

    private static long total(List<LedgerLine> lines, Direction direction) {
        long sum = 0;
        for (LedgerLine line : lines) {
            if (line.direction() == direction) {
                sum = Math.addExact(sum, line.amountMinor());
            }
        }
        return sum;
    }
}
