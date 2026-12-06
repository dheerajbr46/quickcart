package com.quickcart.order.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.messaging.outbox.IdempotentHandler;
import com.quickcart.order.domain.Order;
import com.quickcart.order.domain.OrderStatus;
import com.quickcart.order.domain.ReplyOutcome;
import com.quickcart.order.domain.SagaStep;
import com.quickcart.order.domain.Transition;
import com.quickcart.order.persistence.OrderRepository;
import com.quickcart.order.persistence.OrderRepository.VersionedOrder;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Applies participant replies to the saga (docs/04-order-saga.md, rules 1, 3, 4). One transaction
 * per reply: dedupe row, load, decide (pure domain), save with the version check, outbox writes.
 * <p>
 * Every reply bumps the order's version, even one that changes nothing. So each decision is made
 * on the latest committed state: two replies for one order racing on different topics cannot
 * both decide from the same snapshot; the loser fails the version check, rolls back and is
 * redelivered by the container, then decides again on fresh state.
 */
@Service
public class OrderSagaOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(OrderSagaOrchestrator.class);

    private final IdempotentHandler idempotent;
    private final EnvelopeFactory envelopes;
    private final OrderRepository orders;
    private final SagaOutbox sagaOutbox;
    private final Clock clock;
    private final MeterRegistry meters;

    OrderSagaOrchestrator(IdempotentHandler idempotent, EnvelopeFactory envelopes, OrderRepository orders,
            SagaOutbox sagaOutbox, Clock clock, MeterRegistry meters) {
        this.idempotent = idempotent;
        this.envelopes = envelopes;
        this.orders = orders;
        this.sagaOutbox = sagaOutbox;
        this.clock = clock;
        this.meters = meters;
    }

    public void onReply(EventEnvelope envelope) {
        Record reply = envelopes.payloadOf(envelope);
        boolean applied = idempotent.handle(envelope, () -> apply(envelope, reply));
        if (!applied) {
            meters.counter("quickcart.saga.duplicate_reply", "type", envelope.eventType()).increment();
        }
    }

    private void apply(EventEnvelope envelope, Record reply) {
        UUID orderId = UUID.fromString(envelope.aggregateId());
        Optional<VersionedOrder> loaded = orders.load(orderId);
        if (loaded.isEmpty()) {
            log.warn("{} for unknown order {}", envelope.eventType(), orderId);
            meters.counter("quickcart.saga.unknown_order", "type", envelope.eventType()).increment();
            return;
        }
        Order order = loaded.get().order();
        Instant now = clock.instant();
        Transition transition = order.apply(reply, now);

        orders.update(order, loaded.get().version());
        sagaOutbox.write(order, transition, envelope.eventId(), now);
        record(order, transition, envelope.eventType(), loaded.get().createdAt(), now);
    }

    /**
     * The timeout path for one saga (rule 2), in its own transaction: lock the order if still due, decide
     * (pure domain), save, outbox. Returns false if there was nothing to do. A reply racing with this either is
     * skipped by the lock (and the next scan re-checks) or waits for it and then fails its version check.
     */
    @Transactional
    public boolean timeOut(UUID orderId) {
        Instant now = clock.instant();
        if (!orders.lockIfDue(orderId, now)) {
            return false;
        }
        VersionedOrder loaded = orders.load(orderId).orElseThrow();
        Order order = loaded.order();
        SagaStep step = order.saga().step();
        Transition transition = order.onTimeout(now);

        orders.update(order, loaded.version());   // also persists a cleared deadline (ALERT fires once)
        sagaOutbox.write(order, transition, null, now);
        if (transition.outcome() == ReplyOutcome.NOT_DUE) {
            return false;
        }
        meters.counter("quickcart.saga.timeouts", "step", step.name()).increment();
        if (transition.outcome() == ReplyOutcome.ALERT) {
            log.warn("Order {} is overdue in {} ({}); no automatic cancel after a rider has it", orderId, order.status(),
                    transition.reason());
        }
        record(order, transition, "Timeout", loaded.createdAt(), now);
        return true;
    }

    private void record(Order order, Transition transition, String replyType, Instant createdAt, Instant now) {
        switch (transition.outcome()) {
            case STALE -> {
                log.warn("Stale {} for order {} in {}", replyType, order.id(), order.status());
                meters.counter("quickcart.saga.stale_reply", "type", replyType, "status", order.status().name()).increment();
            }
            case LATE -> {
                log.info("Late {} for order {} in {}: sending {}", replyType, order.id(), order.status(),
                        transition.commands().stream().map(c -> c.getClass().getSimpleName()).toList());
                meters.counter("quickcart.saga.late_reply", "type", replyType).increment();
            }
            default -> {
            }
        }
        if (transition.statusChanged()) {
            log.info("Order {} {} -> {} ({})", order.id(), transition.from(), transition.to(), transition.reason());
            meters.counter("quickcart.orders.status", "status", transition.to().name()).increment();
            if (transition.to() == OrderStatus.CONFIRMED) {
                // The customer-facing latency: stock held and payment authorized (the load tests' SLO).
                meters.timer("quickcart.saga.time_to_confirmed").record(Duration.between(createdAt, now));
            }
            if (transition.to().isTerminal()) {
                meters.timer("quickcart.saga.duration", "outcome", transition.to().name())
                        .record(Duration.between(createdAt, now));
            }
        }
    }
}
