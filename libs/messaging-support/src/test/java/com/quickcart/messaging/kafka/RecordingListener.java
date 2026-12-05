package com.quickcart.messaging.kafka;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.MDC;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.ReleaseStock;
import com.quickcart.messaging.TestInfrastructure;
import com.quickcart.messaging.outbox.IdempotentHandler;

/** A consumer written the way services will write theirs: thin, delegating to IdempotentHandler. */
@Component
class RecordingListener {

    static final String ALWAYS_FAIL = "ALWAYS_FAIL";
    /** Fails until a test "deploys the fix" by setting {@link #fixed}. */
    static final String FAIL_UNTIL_FIXED = "FAIL_UNTIL_FIXED";
    static final java.util.concurrent.atomic.AtomicBoolean fixed = new java.util.concurrent.atomic.AtomicBoolean();

    private final IdempotentHandler handler;
    private final EnvelopeFactory envelopes;
    private final Map<UUID, AtomicInteger> deliveries = new ConcurrentHashMap<>();
    private final Map<UUID, AtomicInteger> applied = new ConcurrentHashMap<>();
    private final Map<UUID, String> correlationInMdc = new ConcurrentHashMap<>();

    RecordingListener(IdempotentHandler handler, EnvelopeFactory envelopes) {
        this.handler = handler;
        this.envelopes = envelopes;
    }

    @KafkaListener(topics = TestInfrastructure.LISTENER_TOPIC)
    void on(EventEnvelope envelope) {
        deliveries.computeIfAbsent(envelope.eventId(), id -> new AtomicInteger()).incrementAndGet();
        correlationInMdc.put(envelope.eventId(), String.valueOf(MDC.get("correlationId")));
        Record payload = envelopes.payloadOf(envelope);   // throws for an unknown eventType
        handler.handle(envelope, () -> {
            if (payload instanceof ReleaseStock release && ALWAYS_FAIL.equals(release.reason())) {
                throw new IllegalStateException("simulated downstream failure");
            }
            if (payload instanceof ReleaseStock release && FAIL_UNTIL_FIXED.equals(release.reason()) && !fixed.get()) {
                throw new IllegalStateException("bug not fixed yet");
            }
            applied.computeIfAbsent(envelope.eventId(), id -> new AtomicInteger()).incrementAndGet();
        });
    }

    int deliveries(UUID eventId) {
        return deliveries.getOrDefault(eventId, new AtomicInteger()).get();
    }

    int applied(UUID eventId) {
        return applied.getOrDefault(eventId, new AtomicInteger()).get();
    }

    String correlationInMdc(UUID eventId) {
        return correlationInMdc.get(eventId);
    }
}
