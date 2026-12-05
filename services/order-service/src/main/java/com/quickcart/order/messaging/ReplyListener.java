package com.quickcart.order.messaging;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.Topics;
import com.quickcart.order.application.OrderSagaOrchestrator;

/** Thin: every participant reply goes to the orchestrator. Retries, DLT and MDC come from messaging-support. */
@Component
class ReplyListener {

    private final OrderSagaOrchestrator orchestrator;

    ReplyListener(OrderSagaOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @KafkaListener(topics = {Topics.INVENTORY_EVENTS, Topics.PAYMENT_EVENTS, Topics.DISPATCH_EVENTS})
    void on(EventEnvelope envelope) {
        orchestrator.onReply(envelope);
    }
}
