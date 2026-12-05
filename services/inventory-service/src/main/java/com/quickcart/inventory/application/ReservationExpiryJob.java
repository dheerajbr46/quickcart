package com.quickcart.inventory.application;

import java.util.List;
import java.util.UUID;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Releases holds nobody confirmed in time. Safe to run on every instance (SKIP LOCKED). */
@Component
public class ReservationExpiryJob {

    static final int BATCH = 200;

    private final ReservationService reservations;
    private final TransactionTemplate transactions;

    ReservationExpiryJob(ReservationService reservations, PlatformTransactionManager transactionManager) {
        this.reservations = reservations;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Scheduled(fixedDelayString = "${quickcart.inventory.expiry-interval:5s}")
    public int run() {
        int total = 0;
        List<UUID> batch;
        do {
            batch = transactions.execute(status -> reservations.expireBatch(BATCH));
            total += batch.size();
        } while (batch.size() == BATCH);
        return total;
    }
}
