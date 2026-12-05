package com.quickcart.payment.application;

import java.time.Clock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.quickcart.payment.client.PspClient;
import com.quickcart.payment.client.PspLookup;
import com.quickcart.payment.config.PaymentProperties;
import com.quickcart.payment.domain.Payment;
import com.quickcart.payment.domain.PaymentStatus;
import com.quickcart.payment.domain.PspOperation;
import com.quickcart.payment.persistence.PaymentRepository;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Settles payments whose outcome we don't know, by asking the PSP for the authorization's current state
 * (looked up by its idempotency key). Covers a PSP call that timed out (AUTH_UNKNOWN), a lost webhook (any
 * *_PENDING), a crash between our commit and the PSP call, and a void sent before the PSP reference was known.
 * Outcomes go through {@link PaymentOutcomes} (compare-and-set), so racing a webhook or another resolver instance
 * is harmless; requests the PSP missed are sent again with the same Idempotency-Key.
 */
@Component
public class PaymentResolver {

    private static final Logger log = LoggerFactory.getLogger(PaymentResolver.class);

    private final PaymentRepository payments;
    private final PspClient psp;
    private final PaymentOutcomes outcomes;
    private final PaymentService paymentService;
    private final TransactionTemplate transactions;
    private final PaymentProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;

    PaymentResolver(PaymentRepository payments, PspClient psp, PaymentOutcomes outcomes, PaymentService paymentService,
            TransactionTemplate transactions, PaymentProperties properties, Clock clock, MeterRegistry meters) {
        this.payments = payments;
        this.psp = psp;
        this.outcomes = outcomes;
        this.paymentService = paymentService;
        this.transactions = transactions;
        this.properties = properties;
        this.clock = clock;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${quickcart.payment.resolver.interval:10s}")
    void scheduled() {
        if (properties.resolver().enabled()) {
            resolveAll();
        }
    }

    /** One pass; returns how many payments changed state. */
    public int resolveAll() {
        int changed = 0;
        var resolver = properties.resolver();
        for (Payment payment : payments.findUnresolved(clock.instant().minus(resolver.staleAfter()), resolver.batchSize())) {
            try {
                String outcome = resolve(payment);
                meters.counter("quickcart.payment.resolver", "status", payment.status().name(), "outcome", outcome).increment();
                if (outcome.startsWith("RESOLVED")) {
                    changed++;
                }
            } catch (RuntimeException e) {
                log.error("Resolving payment {} failed; retrying next pass", payment.id(), e);
                meters.counter("quickcart.payment.resolver_errors").increment();
            }
        }
        return changed;
    }

    /** Returns what happened, for logs and metrics: RESOLVED_*, RESENT_*, WAITING or UNAVAILABLE. */
    String resolve(Payment payment) {
        PspLookup lookup = psp.lookup(payment.pspKey(PspOperation.AUTHORIZE));
        return switch (lookup) {
            case PspLookup.Unavailable unavailable -> {
                log.info("Resolver: PSP unavailable for payment {}: {}", payment.id(), unavailable.reason());
                yield "UNAVAILABLE";
            }
            case PspLookup.NotFound notFound -> notAtPsp(payment);
            case PspLookup.Found found -> {
                if (payment.pspReference() == null && found.pspReference() != null) {
                    payments.setPspReference(payment.id(), found.pspReference());
                }
                Payment current = payments.findById(payment.id()).orElseThrow();
                yield atPsp(current, found.status());
            }
        };
    }

    /** The PSP never received the authorization. Nothing is held, so failing or voiding is safe. */
    private String notAtPsp(Payment payment) {
        return switch (payment.status()) {
            case AUTH_PENDING, AUTH_UNKNOWN -> applied(payment, "FAILED", () -> outcomes.failed(payment.id(), "PSP_UNAVAILABLE"));
            case VOID_PENDING -> applied(payment, "VOIDED", () -> outcomes.voided(payment.id(), "NOT_AT_PSP"));
            default -> {
                log.error("Payment {} is {} but the PSP has no authorization for it", payment.id(), payment.status());
                meters.counter("quickcart.payment.resolver_inconsistent").increment();
                yield "INCONSISTENT";
            }
        };
    }

    private String atPsp(Payment payment, String pspStatus) {
        PaymentStatus status = payment.status();
        return switch (pspStatus) {
            case "AUTHORIZED" -> switch (status) {
                case AUTH_PENDING, AUTH_UNKNOWN -> applied(payment, "AUTHORIZED", () -> outcomes.authorized(payment.id()));
                case VOID_PENDING -> resend(payment, "VOID", () -> paymentService.sendVoid(payment));
                case CAPTURE_PENDING -> resend(payment, "CAPTURE", () -> paymentService.sendCapture(payment));
                default -> "WAITING";
            };
            case "DECLINED" -> applied(payment, "DECLINED", () -> outcomes.declined(payment.id()));
            case "CAPTURED" -> status == PaymentStatus.CAPTURE_PENDING
                    ? applied(payment, "CAPTURED", () -> outcomes.captured(payment.id())) : "WAITING";
            case "VOIDED" -> status == PaymentStatus.VOID_PENDING
                    ? applied(payment, "VOIDED", () -> outcomes.voided(payment.id())) : "WAITING";
            // Still deciding: its webhook will settle it. A void may overtake a pending authorization.
            case "PENDING" -> status == PaymentStatus.VOID_PENDING ? resend(payment, "VOID", () -> paymentService.sendVoid(payment))
                    : "WAITING";
            default -> {
                log.warn("Resolver: unknown PSP status {} for payment {}", pspStatus, payment.id());
                yield "WAITING";
            }
        };
    }

    private String applied(Payment payment, String what, java.util.function.BooleanSupplier change) {
        Boolean changed = transactions.execute(status -> change.getAsBoolean());
        if (Boolean.TRUE.equals(changed)) {
            log.info("Resolver: payment {} {} -> {}", payment.id(), payment.status(), what);
            return "RESOLVED_" + what;
        }
        return "WAITING";   // a webhook got there first
    }

    private String resend(Payment payment, String what, Runnable send) {
        log.info("Resolver: payment {} is {}; sending the {} again", payment.id(), payment.status(), what);
        send.run();
        return "RESENT_" + what;
    }
}
