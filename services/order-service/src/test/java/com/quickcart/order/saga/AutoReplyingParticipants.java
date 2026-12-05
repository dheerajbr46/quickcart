package com.quickcart.order.saga;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;

import com.quickcart.contracts.AssignRider;
import com.quickcart.contracts.AssignmentCancelled;
import com.quickcart.contracts.AuthorizePayment;
import com.quickcart.contracts.CancelAssignment;
import com.quickcart.contracts.CapturePayment;
import com.quickcart.contracts.CommitStock;
import com.quickcart.contracts.ConfirmReservation;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.OrderDelivered;
import com.quickcart.contracts.OrderPickedUp;
import com.quickcart.contracts.PaymentAuthorizationFailed;
import com.quickcart.contracts.PaymentAuthorized;
import com.quickcart.contracts.PaymentCaptured;
import com.quickcart.contracts.PaymentVoided;
import com.quickcart.contracts.ReleaseStock;
import com.quickcart.contracts.ReservationConfirmed;
import com.quickcart.contracts.ReserveStock;
import com.quickcart.contracts.RiderAssigned;
import com.quickcart.contracts.StockCommitted;
import com.quickcart.contracts.StockReleased;
import com.quickcart.contracts.StockReserved;
import com.quickcart.contracts.Topics;
import com.quickcart.contracts.VoidPayment;
import com.quickcart.messaging.MessagingJson;

/**
 * Test-only stand-ins for inventory, payment and dispatch: they consume the real commands from
 * Kafka and answer like the real services would. The token "tok_decline" makes authorization fail.
 * Orders listed in {@link #IGNORED} get no answers, so a test can drive them by hand.
 */
@TestConfiguration(proxyBeanMethods = false)
public class AutoReplyingParticipants {

    public static final Set<UUID> IGNORED = ConcurrentHashMap.newKeySet();
    static final UUID RIDER = UUID.fromString("01954a5e-2222-7000-8000-000000000009");

    @Bean
    Participants participants(KafkaTemplate<String, String> kafka, EnvelopeFactory envelopes) {
        return new Participants(kafka, envelopes);
    }

    public static class Participants {

        private final KafkaTemplate<String, String> kafka;
        private final EnvelopeFactory envelopes;

        Participants(KafkaTemplate<String, String> kafka, EnvelopeFactory envelopes) {
            this.kafka = kafka;
            this.envelopes = envelopes;
        }

        @KafkaListener(topics = {Topics.INVENTORY_COMMANDS, Topics.PAYMENT_COMMANDS, Topics.DISPATCH_COMMANDS},
                groupId = "fake-participants")
        void on(EventEnvelope command) {
            UUID orderId = UUID.fromString(command.aggregateId());
            if (IGNORED.contains(orderId)) {
                return;
            }
            switch (envelopes.payloadOf(command)) {
                case ReserveStock c -> reply(Topics.INVENTORY_EVENTS, command, new StockReserved(orderId, UUID.randomUUID(), Instant.now().plusSeconds(300)));
                case ConfirmReservation c -> reply(Topics.INVENTORY_EVENTS, command, new ReservationConfirmed(orderId));
                case ReleaseStock c -> reply(Topics.INVENTORY_EVENTS, command, new StockReleased(orderId, c.reason()));
                case CommitStock c -> reply(Topics.INVENTORY_EVENTS, command, new StockCommitted(orderId));
                case AuthorizePayment c when "tok_decline".equals(c.paymentMethodToken()) ->
                        reply(Topics.PAYMENT_EVENTS, command, new PaymentAuthorizationFailed(orderId, "DECLINED"));
                case AuthorizePayment c -> reply(Topics.PAYMENT_EVENTS, command, new PaymentAuthorized(orderId, UUID.randomUUID(), c.amountMinor(), c.currency()));
                case VoidPayment c -> reply(Topics.PAYMENT_EVENTS, command, new PaymentVoided(orderId, null));
                case CapturePayment c -> reply(Topics.PAYMENT_EVENTS, command, new PaymentCaptured(orderId, UUID.randomUUID(), 0, "INR"));
                case AssignRider c -> {   // same key, same partition: the order sees these in this order
                    reply(Topics.DISPATCH_EVENTS, command, new RiderAssigned(orderId, RIDER, 300));
                    reply(Topics.DISPATCH_EVENTS, command, new OrderPickedUp(orderId, RIDER, Instant.now()));
                    reply(Topics.DISPATCH_EVENTS, command, new OrderDelivered(orderId, RIDER, Instant.now()));
                }
                case CancelAssignment c -> reply(Topics.DISPATCH_EVENTS, command, new AssignmentCancelled(orderId, null));
                default -> throw new IllegalArgumentException(command.eventType());
            }
        }

        private void reply(String topic, EventEnvelope cause, Record payload) {
            EventEnvelope reply = envelopes.wrap(payload, cause.aggregateId(), cause.correlationId(), cause.eventId());
            kafka.send(topic, cause.aggregateId(), MessagingJson.MAPPER.writeValueAsString(reply)).join();
        }
    }
}
