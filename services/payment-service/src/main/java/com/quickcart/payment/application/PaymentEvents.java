package com.quickcart.payment.application;

import java.util.UUID;

import org.springframework.stereotype.Component;

import com.quickcart.contracts.PaymentVoided;
import com.quickcart.contracts.Topics;
import com.quickcart.messaging.outbox.OutboxWriter;
import com.quickcart.payment.domain.Payment;

/** Writes payment.events to the outbox (caller's transaction), keyed by orderId, correlated with the saga. */
@Component
public class PaymentEvents {

    private final OutboxWriter outbox;

    PaymentEvents(OutboxWriter outbox) {
        this.outbox = outbox;
    }

    public void publish(Payment payment, Record event) {
        outbox.append(Topics.PAYMENT_EVENTS, payment.orderId().toString(), event,
                payment.correlationId() == null ? payment.orderId() : payment.correlationId(), null);
    }

    public void publishVoided(UUID orderId, UUID paymentId, UUID correlationId) {
        outbox.append(Topics.PAYMENT_EVENTS, orderId.toString(), new PaymentVoided(orderId, paymentId),
                correlationId == null ? orderId : correlationId, null);
    }
}
