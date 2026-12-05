package com.quickcart.payment.api;

import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.payment.domain.Payment;
import com.quickcart.payment.persistence.LedgerRepository;
import com.quickcart.payment.persistence.LedgerRepository.AccountBalance;
import com.quickcart.payment.persistence.PaymentRepository;

@RestController
class PaymentController {

    private final PaymentRepository payments;
    private final LedgerRepository ledger;

    PaymentController(PaymentRepository payments, LedgerRepository ledger) {
        this.payments = payments;
        this.ledger = ledger;
    }

    /** TODO(phase 3): customer from the JWT; role ops may read any payment. */
    @GetMapping("/payments/{orderId}")
    PaymentView get(@PathVariable UUID orderId, @RequestHeader("X-Customer-Id") String customerId) {
        return payments.findByOrderId(orderId).filter(p -> p.customerId().equals(customerId)).map(PaymentView::of)
                .orElseThrow(() -> new PaymentNotFoundException(orderId));
    }

    /** TODO(phase 3): ops role only. */
    @GetMapping("/admin/ledger/balances")
    LedgerBalances balances() {
        List<AccountBalance> accounts = ledger.balances();
        long debits = accounts.stream().mapToLong(AccountBalance::debitsMinor).sum();
        long credits = accounts.stream().mapToLong(AccountBalance::creditsMinor).sum();
        return new LedgerBalances(accounts, debits, credits, debits == credits);
    }

    record PaymentView(UUID paymentId, UUID orderId, String status, long amountMinor, String currency, String failureReason) {
        static PaymentView of(Payment p) {
            return new PaymentView(p.id(), p.orderId(), p.status().name(), p.amountMinor(), p.currency(), p.failureReason());
        }
    }

    record LedgerBalances(List<AccountBalance> accounts, long totalDebitsMinor, long totalCreditsMinor, boolean balanced) {
    }

    static class PaymentNotFoundException extends RuntimeException {
        PaymentNotFoundException(UUID orderId) {
            super("No payment for order " + orderId);
        }
    }
}
