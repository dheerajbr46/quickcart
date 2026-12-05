package com.quickcart.order.domain;

import java.time.Instant;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Saga state persisted beside the order (table saga_instance): the step being waited on, its
 * deadline (null when nothing is waited on), and compensations not yet acknowledged.
 */
public record SagaInstance(SagaStep step, Instant stepDeadline, Set<Compensation> pendingCompensations) {

    public SagaInstance {
        Objects.requireNonNull(step);
        pendingCompensations = pendingCompensations == null || pendingCompensations.isEmpty()
                ? Set.of() : Set.copyOf(EnumSet.copyOf(pendingCompensations));
    }
}
