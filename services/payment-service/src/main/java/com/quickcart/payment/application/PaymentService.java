package com.quickcart.payment.application;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.quickcart.contracts.AuthorizePayment;
import com.quickcart.contracts.CapturePayment;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.PaymentAuthorizationFailed;
import com.quickcart.contracts.PaymentAuthorized;
import com.quickcart.contracts.PaymentCaptured;
import com.quickcart.contracts.PaymentVoided;
import com.quickcart.contracts.VoidPayment;
import com.quickcart.messaging.Ids;
import com.quickcart.messaging.outbox.IdempotentHandler;
import com.quickcart.payment.client.PspClient;
import com.quickcart.payment.client.PspResponse;
import com.quickcart.payment.domain.Payment;
import com.quickcart.payment.domain.PaymentStatus;
import com.quickcart.payment.domain.PspOperation;
import com.quickcart.payment.persistence.PaymentRepository;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Payment commands. The pattern for each: one transaction records the intent (dedupe row + state
 * change), it commits, and only then is the PSP called. A network call never runs inside a
 * transaction, and a crash after the commit leaves a *_PENDING row the resolver can finish
 * (TODO(phase 2): AUTH_PENDING/AUTH_UNKNOWN/CAPTURE_PENDING/VOID_PENDING resolver).
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository payments;
    private final PspClient psp;
    private final PaymentEvents events;
    private final IdempotentHandler idempotent;
    private final TransactionTemplate transactions;
    private final MeterRegistry meters;

    PaymentService(PaymentRepository payments, PspClient psp, PaymentEvents events, IdempotentHandler idempotent,
            TransactionTemplate transactions, MeterRegistry meters) {
        this.payments = payments;
        this.psp = psp;
        this.events = events;
        this.idempotent = idempotent;
        this.transactions = transactions;
        this.meters = meters;
    }

    public void authorize(EventEnvelope envelope, AuthorizePayment command) {
        AtomicReference<Payment> created = new AtomicReference<>();
        idempotent.handle(envelope, () -> {
            var existing = payments.findByOrderId(command.orderId());
            if (existing.isPresent()) {
                reemitAuthorization(existing.get());   // same order, new message: answer with what we know
                return;
            }
            Payment payment = new Payment(Ids.newId(), command.orderId(), command.customerId(), command.storeId(),
                    command.amountMinor(), command.itemsSubtotalMinor(), command.deliveryFeeMinor(), command.currency(),
                    PaymentStatus.AUTH_PENDING, null, null, envelope.correlationId());
            payments.insert(payment);
            created.set(payment);
        });
        Payment payment = created.get();
        if (payment == null) {
            return;
        }
        PspResponse response = call(payment, PspOperation.AUTHORIZE, () -> psp.authorize(payment, command.paymentMethodToken()));
        switch (response) {
            case PspResponse.Accepted accepted -> payments.setPspReference(payment.id(), accepted.pspReference());
            case PspResponse.Rejected rejected -> transactions.executeWithoutResult(status ->
                    payments.transition(payment.id(), PaymentStatus.AWAITING_AUTHORIZATION, PaymentStatus.AUTH_FAILED,
                            "PSP_REJECTED_" + rejected.httpStatus()).ifPresent(failed ->
                            events.publish(failed, new PaymentAuthorizationFailed(failed.orderId(), "PSP_REJECTED"))));
            // We do not know whether the PSP has it. TODO(phase 2): retry, then the resolver asks the PSP.
            case PspResponse.Unavailable unavailable -> transactions.executeWithoutResult(status ->
                    payments.transition(payment.id(), List.of(PaymentStatus.AUTH_PENDING), PaymentStatus.AUTH_UNKNOWN,
                            unavailable.reason()));
        }
    }

    public void capture(EventEnvelope envelope, CapturePayment command) {
        AtomicReference<Payment> toCapture = new AtomicReference<>();
        idempotent.handle(envelope, () -> {
            Payment payment = payments.findByOrderId(command.orderId()).orElse(null);
            if (payment == null) {
                invariantBroken("CapturePayment for order " + command.orderId() + " without a payment", "capture_without_payment");
                return;
            }
            switch (payment.status()) {
                case AUTHORIZED -> toCapture.set(payments.transition(payment.id(), List.of(PaymentStatus.AUTHORIZED),
                        PaymentStatus.CAPTURE_PENDING, null).orElseThrow());
                case CAPTURE_PENDING -> toCapture.set(payment);   // redelivered: ask again, the key makes it safe
                case CAPTURED -> events.publish(payment, new PaymentCaptured(payment.orderId(), payment.id(),
                        payment.amountMinor(), payment.currency()));
                default -> invariantBroken("CapturePayment for order " + command.orderId() + " in " + payment.status(),
                        "capture_invalid_state");
            }
        });
        Payment payment = toCapture.get();
        if (payment != null) {
            PspResponse response = call(payment, PspOperation.CAPTURE, () -> psp.capture(payment));
            if (!(response instanceof PspResponse.Accepted)) {
                // Stays CAPTURE_PENDING (ADR-0006). TODO(phase 2): resolver retries, alert after N attempts.
                log.error("Capture of payment {} failed: {}", payment.id(), response);
                meters.counter("quickcart.payment.capture_failed").increment();
            }
        }
    }

    public void voidPayment(EventEnvelope envelope, VoidPayment command) {
        AtomicReference<Payment> toVoid = new AtomicReference<>();
        idempotent.handle(envelope, () -> {
            Payment payment = payments.findByOrderId(command.orderId()).orElse(null);
            if (payment == null) {
                // Never authorized. AuthorizePayment for the same order would be on the same
                // partition before this command, so it cannot arrive later.
                events.publishVoided(command.orderId(), null, envelope.correlationId());
                return;
            }
            switch (payment.status()) {
                case AUTH_PENDING, AUTH_UNKNOWN, AUTHORIZED -> toVoid.set(payments.transition(payment.id(),
                        PaymentStatus.VOIDABLE, PaymentStatus.VOID_PENDING, null).orElseThrow());
                case VOID_PENDING -> toVoid.set(payment);
                case AUTH_FAILED, VOIDED -> events.publish(payment, new PaymentVoided(payment.orderId(), payment.id()));
                case CAPTURE_PENDING, CAPTURED -> invariantBroken("VoidPayment for order " + command.orderId()
                        + " after capture", "void_after_capture");
            }
        });
        Payment payment = toVoid.get();
        if (payment == null) {
            return;
        }
        if (payment.pspReference() == null) {
            // The PSP never answered the authorization. TODO(phase 2): resolver looks it up by key, then voids.
            log.warn("Void of payment {} waits for the resolver: no PSP reference yet", payment.id());
            return;
        }
        PspResponse response = call(payment, PspOperation.VOID, () -> psp.voidAuthorization(payment));
        if (response instanceof PspResponse.Rejected rejected && rejected.httpStatus() == 404) {
            // The PSP has no such authorization: nothing is held.
            transactions.executeWithoutResult(status -> payments.transition(payment.id(), List.of(PaymentStatus.VOID_PENDING),
                    PaymentStatus.VOIDED, "NOT_AT_PSP").ifPresent(voided ->
                    events.publish(voided, new PaymentVoided(voided.orderId(), voided.id()))));
        } else if (!(response instanceof PspResponse.Accepted)) {
            // A 409 means the authorization was declined or already resolved; its webhook settles it.
            log.warn("Void of payment {} answered {}", payment.id(), response);
        }
    }

    private void reemitAuthorization(Payment payment) {
        switch (payment.status()) {
            case AUTHORIZED, CAPTURE_PENDING, CAPTURED -> events.publish(payment,
                    new PaymentAuthorized(payment.orderId(), payment.id(), payment.amountMinor(), payment.currency()));
            case AUTH_FAILED -> events.publish(payment, new PaymentAuthorizationFailed(payment.orderId(),
                    payment.failureReason() == null ? "DECLINED" : payment.failureReason()));
            default -> {   // pending or voided: the outcome is announced when it is known
            }
        }
    }

    private PspResponse call(Payment payment, PspOperation operation, java.util.function.Supplier<PspResponse> request) {
        long started = System.nanoTime();
        PspResponse response = request.get();
        long latencyMs = (System.nanoTime() - started) / 1_000_000;
        Integer httpStatus = switch (response) {
            case PspResponse.Accepted a -> a.httpStatus();
            case PspResponse.Rejected r -> r.httpStatus();
            case PspResponse.Unavailable u -> u.httpStatus();
        };
        String outcome = response.getClass().getSimpleName().toUpperCase();
        if (response instanceof PspResponse.Unavailable unavailable) {
            log.warn("PSP {} for payment {} unavailable: {}", operation, payment.id(), unavailable.reason());
        }
        payments.recordAttempt(Ids.newId(), payment.id(), operation, payment.pspKey(operation), httpStatus, outcome, latencyMs);
        meters.timer("quickcart.payment.psp_calls", "operation", operation.name(), "outcome", outcome)
                .record(java.time.Duration.ofMillis(latencyMs));
        return response;
    }

    private void invariantBroken(String message, String metric) {
        log.error(message);
        meters.counter("quickcart.payment." + metric).increment();
    }
}
