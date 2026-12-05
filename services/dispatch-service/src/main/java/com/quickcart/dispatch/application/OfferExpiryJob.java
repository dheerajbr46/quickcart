package com.quickcart.dispatch.application;

import java.time.Clock;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.quickcart.dispatch.config.DispatchProperties;
import com.quickcart.dispatch.persistence.DispatchRepository;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Expires offers nobody answered within the offer TTL and moves the order on to the next rider (or to FAILED if the
 * search deadline has passed). Same shape as {@link SearchRetryJob}: unlocked id scan, one transaction per offer.
 */
@Component
public class OfferExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(OfferExpiryJob.class);

    private final DispatchService dispatch;
    private final DispatchRepository repository;
    private final DispatchProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;

    OfferExpiryJob(DispatchService dispatch, DispatchRepository repository, DispatchProperties properties, Clock clock,
            MeterRegistry meters) {
        this.dispatch = dispatch;
        this.repository = repository;
        this.properties = properties;
        this.clock = clock;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${quickcart.dispatch.expiry-interval:2s}")
    void scheduled() {
        if (properties.jobsEnabled()) {
            run();
        }
    }

    /** One pass. Returns how many offers were expired. */
    public int run() {
        int expired = 0;
        for (UUID orderId : repository.expiredOfferOrders(clock.instant(), properties.jobBatchSize())) {
            try {
                if (dispatch.expireOffer(orderId)) {
                    expired++;
                }
            } catch (RuntimeException e) {
                log.error("Expiring the offer for order {} failed; retrying next pass", orderId, e);
                meters.counter("quickcart.dispatch.job_errors", "job", "offer_expiry").increment();
            }
        }
        return expired;
    }
}
