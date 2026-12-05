package com.quickcart.payment.application;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.quickcart.contracts.PaymentAuthorizationFailed;
import com.quickcart.contracts.PaymentAuthorized;
import com.quickcart.contracts.PaymentCaptured;
import com.quickcart.contracts.PaymentVoided;
import com.quickcart.messaging.Ids;
import com.quickcart.payment.config.PaymentProperties;
import com.quickcart.payment.domain.Payment;
import com.quickcart.payment.domain.PaymentStatus;
import com.quickcart.payment.domain.ledger.CaptureJournal;
import com.quickcart.payment.persistence.LedgerRepository;
import com.quickcart.payment.persistence.PaymentRepository;

/**
 * What the PSP told us, applied to a payment: a compare-and-set transition, plus its event (and on capture the
 * journal). Shared by webhooks and the resolver, so both paths apply an outcome the same way, and whichever comes
 * second finds the status already moved and does nothing. Callers provide the transaction. Each method returns
 * whether it changed anything.
 */
@Component
public class PaymentOutcomes {

    private final PaymentRepository payments;
    private final LedgerRepository ledger;
    private final PaymentEvents events;
    private final PaymentProperties properties;

    PaymentOutcomes(PaymentRepository payments, LedgerRepository ledger, PaymentEvents events, PaymentProperties properties) {
        this.payments = payments;
        this.ledger = ledger;
        this.events = events;
        this.properties = properties;
    }

    /** AUTH_PENDING / AUTH_UNKNOWN → AUTHORIZED. After a void it is ignored: the void won. */
    public boolean authorized(UUID paymentId) {
        return payments.transition(paymentId, PaymentStatus.AWAITING_AUTHORIZATION, PaymentStatus.AUTHORIZED, null)
                .map(p -> {
                    events.publish(p, new PaymentAuthorized(p.orderId(), p.id(), p.amountMinor(), p.currency()));
                    return true;
                }).orElse(false);
    }

    /** Declined while awaiting → AUTH_FAILED. Declined while a void was pending → nothing is held: VOIDED. */
    public boolean declined(UUID paymentId) {
        if (failed(paymentId, "DECLINED")) {
            return true;
        }
        return voided(paymentId, "DECLINED");
    }

    /** AUTH_PENDING / AUTH_UNKNOWN → AUTH_FAILED with {@code reason}. */
    public boolean failed(UUID paymentId, String reason) {
        Optional<Payment> failed = payments.transition(paymentId, PaymentStatus.AWAITING_AUTHORIZATION,
                PaymentStatus.AUTH_FAILED, reason);
        failed.ifPresent(p -> events.publish(p, new PaymentAuthorizationFailed(p.orderId(), reason)));
        return failed.isPresent();
    }

    /** CAPTURE_PENDING → CAPTURED, with the journal entry in the same transaction. */
    public boolean captured(UUID paymentId) {
        return payments.transition(paymentId, List.of(PaymentStatus.CAPTURE_PENDING), PaymentStatus.CAPTURED, null)
                .map(p -> {
                    ledger.post(CaptureJournal.forCapture(Ids.newId(), p, properties.commissionBps()));
                    events.publish(p, new PaymentCaptured(p.orderId(), p.id(), p.amountMinor(), p.currency()));
                    return true;
                }).orElse(false);
    }

    /** VOID_PENDING → VOIDED. */
    public boolean voided(UUID paymentId) {
        return voided(paymentId, null);
    }

    public boolean voided(UUID paymentId, String reason) {
        return payments.transition(paymentId, List.of(PaymentStatus.VOID_PENDING), PaymentStatus.VOIDED, reason)
                .map(p -> {
                    events.publish(p, new PaymentVoided(p.orderId(), p.id()));
                    return true;
                }).orElse(false);
    }
}
