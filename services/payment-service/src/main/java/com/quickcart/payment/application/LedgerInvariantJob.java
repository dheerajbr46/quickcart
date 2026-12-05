package com.quickcart.payment.application;

import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.quickcart.payment.persistence.LedgerRepository;

import io.micrometer.core.instrument.MeterRegistry;

/** Belt and braces: the DB already refuses unbalanced entries; this proves it stays that way. */
@Component
class LedgerInvariantJob {

    private static final Logger log = LoggerFactory.getLogger(LedgerInvariantJob.class);

    private final LedgerRepository ledger;
    private final AtomicInteger unbalanced = new AtomicInteger();

    LedgerInvariantJob(LedgerRepository ledger, MeterRegistry meters) {
        this.ledger = ledger;
        meters.gauge("quickcart.ledger.unbalanced_entries", unbalanced);
    }

    @Scheduled(fixedDelayString = "${quickcart.payment.ledger-check-interval:60s}")
    void check() {
        int count = ledger.unbalancedEntries();
        unbalanced.set(count);
        if (count > 0) {
            log.error("{} unbalanced journal entries", count);
        }
    }
}
