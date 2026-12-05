package com.quickcart.payment.domain.ledger;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.quickcart.payment.domain.Payment;

/**
 * The journal for a captured payment:
 * <pre>
 * DEBIT  PSP_CLEARING                 total
 * CREDIT MERCHANT_PAYABLE:storeId     subtotal - commission
 * CREDIT PLATFORM_COMMISSION          commission
 * CREDIT DELIVERY_FEE_REVENUE         deliveryFee
 * </pre>
 * Commission is floored to the paisa and the remainder goes to the merchant, so the platform never
 * rounds in its own favour by more than one paisa and the entry always balances exactly.
 * Zero-amount lines are omitted (ledger amounts are strictly positive).
 */
public final class CaptureJournal {

    private CaptureJournal() {
    }

    public static long commission(long itemsSubtotalMinor, int commissionBps) {
        if (itemsSubtotalMinor < 0 || commissionBps < 0 || commissionBps > 10_000) {
            throw new IllegalArgumentException("Invalid subtotal or rate");
        }
        return Math.multiplyExact(itemsSubtotalMinor, commissionBps) / 10_000;   // floor for non-negative values
    }

    public static JournalEntry forCapture(UUID entryId, Payment payment, int commissionBps) {
        if (Math.addExact(payment.itemsSubtotalMinor(), payment.deliveryFeeMinor()) != payment.amountMinor()) {
            throw new UnbalancedJournalException("Payment " + payment.id() + ": subtotal + fee != amount");
        }
        long commission = commission(payment.itemsSubtotalMinor(), commissionBps);
        List<LedgerLine> lines = new ArrayList<>();
        add(lines, Accounts.PSP_CLEARING, Direction.DEBIT, payment.amountMinor());
        add(lines, Accounts.merchantPayable(payment.storeId()), Direction.CREDIT, payment.itemsSubtotalMinor() - commission);
        add(lines, Accounts.PLATFORM_COMMISSION, Direction.CREDIT, commission);
        add(lines, Accounts.DELIVERY_FEE_REVENUE, Direction.CREDIT, payment.deliveryFeeMinor());
        return new JournalEntry(entryId, payment.id(), "Capture for order " + payment.orderId(), lines);
    }

    private static void add(List<LedgerLine> lines, String account, Direction direction, long amount) {
        if (amount > 0) {
            lines.add(new LedgerLine(account, direction, amount));
        }
    }
}
