package com.quickcart.payment.api;

import java.util.List;
import java.util.UUID;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.payment.domain.Payment;
import com.quickcart.payment.persistence.LedgerRepository;
import com.quickcart.payment.persistence.LedgerRepository.AccountBalance;
import com.quickcart.payment.persistence.PaymentRepository;
import com.quickcart.web.security.Roles;

@RestController
class PaymentController {

    private final PaymentRepository payments;
    private final LedgerRepository ledger;

    PaymentController(PaymentRepository payments, LedgerRepository ledger) {
        this.payments = payments;
        this.ledger = ledger;
    }

    /** The caller's own payment (JWT {@code sub}); ops read any. Someone else's is a 404, so ids cannot be probed. */
    @GetMapping("/payments/{orderId}")
    PaymentView get(@PathVariable UUID orderId, @AuthenticationPrincipal Jwt caller, Authentication auth) {
        boolean ops = auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals(Roles.authority(Roles.OPS)));
        return payments.findByOrderId(orderId).filter(p -> ops || p.customerId().equals(caller.getSubject()))
                .map(PaymentView::of).orElseThrow(() -> new PaymentNotFoundException(orderId));
    }

    /** Ops/admin (the shared {@code /admin/**} rule). */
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
