package com.quickcart.dispatch.application;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.quickcart.dispatch.application.DispatchService.SearchOutcome;
import com.quickcart.dispatch.config.DispatchProperties;
import com.quickcart.dispatch.persistence.DispatchRepository;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Re-runs matching for SEARCHING assignments (a rider may have come online) and fails those past their search
 * deadline. Reads the due ids without locks, then one transaction per assignment (lock with SKIP LOCKED, re-check),
 * as the saga timeout scanner does (ADR-0009): one bad row cannot stall the rest, and instances share the work.
 */
@Component
public class SearchRetryJob {

    private static final Logger log = LoggerFactory.getLogger(SearchRetryJob.class);

    private final DispatchService dispatch;
    private final DispatchRepository repository;
    private final DispatchProperties properties;
    private final MeterRegistry meters;

    SearchRetryJob(DispatchService dispatch, DispatchRepository repository, DispatchProperties properties, MeterRegistry meters) {
        this.dispatch = dispatch;
        this.repository = repository;
        this.properties = properties;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${quickcart.dispatch.retry-interval:5s}")
    void scheduled() {
        if (properties.jobsEnabled()) {
            run();
        }
    }

    /** One pass. Returns how many assignments got an offer. */
    public int run() {
        int offered = 0;
        for (UUID orderId : repository.searchingOrders(properties.jobBatchSize())) {
            try {
                if (dispatch.retrySearch(orderId) == SearchOutcome.OFFERED) {
                    offered++;
                }
            } catch (RuntimeException e) {
                log.error("Search retry for order {} failed; retrying next pass", orderId, e);
                meters.counter("quickcart.dispatch.job_errors", "job", "search_retry").increment();
            }
        }
        return offered;
    }
}
