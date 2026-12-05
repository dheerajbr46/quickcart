package com.quickcart.payment.messaging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.quickcart.contracts.AuthorizePayment;
import com.quickcart.contracts.CapturePayment;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.Topics;
import com.quickcart.contracts.VoidPayment;
import com.quickcart.payment.application.PaymentService;

@Component
class PaymentCommandListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentCommandListener.class);

    private final EnvelopeFactory envelopes;
    private final PaymentService payments;

    PaymentCommandListener(EnvelopeFactory envelopes, PaymentService payments) {
        this.envelopes = envelopes;
        this.payments = payments;
    }

    @KafkaListener(topics = Topics.PAYMENT_COMMANDS)
    void on(EventEnvelope envelope) {
        switch (envelopes.payloadOf(envelope)) {
            case AuthorizePayment command -> payments.authorize(envelope, command);
            case CapturePayment command -> payments.capture(envelope, command);
            case VoidPayment command -> payments.voidPayment(envelope, command);
            default -> log.warn("Ignoring {} on {}", envelope.eventType(), Topics.PAYMENT_COMMANDS);
        }
    }
}
