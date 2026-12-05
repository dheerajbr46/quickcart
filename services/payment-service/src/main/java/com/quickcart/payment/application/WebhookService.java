package com.quickcart.payment.application;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.payment.config.PaymentProperties;
import com.quickcart.payment.domain.Payment;
import com.quickcart.payment.persistence.PaymentRepository;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * PSP webhooks: verify the signature, dedupe on pspEventId, apply the transition, write the event
 * (and on capture the journal), all in one transaction. A webhook for a payment we cannot find
 * fails, so the PSP redelivers it; the dedupe row rolls back with it.
 */
@Service
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);

    private final PaymentRepository payments;
    private final PaymentOutcomes outcomes;
    private final MeterRegistry meters;
    private final byte[] secret;

    WebhookService(PaymentRepository payments, PaymentOutcomes outcomes, PaymentProperties properties, MeterRegistry meters) {
        this.payments = payments;
        this.outcomes = outcomes;
        this.meters = meters;
        this.secret = properties.webhookSecret().getBytes(StandardCharsets.UTF_8);
    }

    /** Constant-time comparison, so the signature cannot be guessed byte by byte from response times. */
    public boolean signatureValid(byte[] body, String signature) {
        if (signature == null) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] expected = HexFormat.of().formatHex(mac.doFinal(body)).getBytes(StandardCharsets.US_ASCII);
            return MessageDigest.isEqual(expected, signature.toLowerCase().getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Transactional
    public Outcome handle(byte[] body) {
        String json = new String(body, StandardCharsets.UTF_8);
        PspEvent event = MessagingJson.MAPPER.readValue(json, PspEvent.class);
        if (event.pspEventId() == null || event.type() == null) {
            throw new IllegalArgumentException("Webhook without pspEventId or type");
        }
        if (!payments.recordWebhook(event.pspEventId(), json)) {
            meters.counter("quickcart.payment.webhooks", "type", event.type(), "outcome", "duplicate").increment();
            return Outcome.DUPLICATE;
        }
        Payment payment = find(event).orElseThrow(() -> new PaymentNotFoundException(event.pspEventId()));
        if (event.pspReference() != null) {
            payments.setPspReference(payment.id(), event.pspReference());
        }
        boolean applied = switch (event.type()) {
            case "AUTHORIZATION_SUCCEEDED" -> outcomes.authorized(payment.id());
            case "AUTHORIZATION_DECLINED" -> outcomes.declined(payment.id());
            case "CAPTURE_SUCCEEDED" -> outcomes.captured(payment.id());
            case "VOID_SUCCEEDED" -> outcomes.voided(payment.id());
            default -> false;
        };
        if (!applied) {
            // e.g. an authorization succeeding after we voided: the PSP's void wins, nothing to announce.
            log.warn("Webhook {} {} ignored for payment {} in {}", event.type(), event.pspEventId(), payment.id(), payment.status());
        }
        meters.counter("quickcart.payment.webhooks", "type", event.type(), "outcome", applied ? "applied" : "ignored").increment();
        return applied ? Outcome.APPLIED : Outcome.IGNORED;
    }

    private Optional<Payment> find(PspEvent event) {
        UUID paymentId = Payment.paymentIdFromKey(event.idempotencyKey());
        Optional<Payment> payment = paymentId == null ? Optional.empty() : payments.findById(paymentId);
        return payment.isPresent() || event.pspReference() == null ? payment : payments.findByPspReference(event.pspReference());
    }

    public enum Outcome {
        APPLIED, IGNORED, DUPLICATE
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PspEvent(String pspEventId, String type, String pspReference, String idempotencyKey, Long amountMinor) {
    }

    public static class PaymentNotFoundException extends RuntimeException {
        PaymentNotFoundException(String eventId) {
            super("No payment for PSP event " + eventId);
        }
    }
}
