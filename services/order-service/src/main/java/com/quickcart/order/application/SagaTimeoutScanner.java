package com.quickcart.order.application;

import java.time.Clock;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.quickcart.order.config.OrderProperties;
import com.quickcart.order.persistence.OrderRepository;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Times out sagas past their step deadline (docs/04-order-saga.md, rule 2). Safe on any number of instances:
 * each saga is handled in its own transaction under a SKIP LOCKED row lock with the deadline re-checked, so one
 * saga is timed out once, and one failing saga cannot roll back or block the others.
 */
@Component
public class SagaTimeoutScanner {

    private static final Logger log = LoggerFactory.getLogger(SagaTimeoutScanner.class);

    private final OrderRepository orders;
    private final OrderSagaOrchestrator orchestrator;
    private final OrderProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;

    SagaTimeoutScanner(OrderRepository orders, OrderSagaOrchestrator orchestrator, OrderProperties properties, Clock clock,
            MeterRegistry meters) {
        this.orders = orders;
        this.orchestrator = orchestrator;
        this.properties = properties;
        this.clock = clock;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${quickcart.order.saga.scan-interval:1s}")
    void scheduled() {
        if (properties.saga().scannerEnabled()) {
            scan();
        }
    }

    /** One pass; returns how many sagas this call timed out. */
    public int scan() {
        int timedOut = 0;
        for (UUID orderId : orders.dueSagas(clock.instant(), properties.saga().scanBatchSize())) {
            try {
                if (orchestrator.timeOut(orderId)) {
                    timedOut++;
                }
            } catch (RuntimeException e) {
                log.error("Timing out order {} failed; retrying next scan", orderId, e);
                meters.counter("quickcart.saga.timeout_errors").increment();
            }
        }
        return timedOut;
    }
}
