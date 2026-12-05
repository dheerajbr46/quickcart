package com.quickcart.dispatch.application;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.quickcart.dispatch.config.DispatchProperties;

/** Re-runs matching for SEARCHING assignments (riders come online, finish orders). Safe on many instances. */
@Component
public class SearchRetryJob {

    private final DispatchService dispatch;
    private final com.quickcart.dispatch.persistence.DispatchRepository repository;
    private final TransactionTemplate transactions;
    private final DispatchProperties properties;

    SearchRetryJob(DispatchService dispatch, com.quickcart.dispatch.persistence.DispatchRepository repository,
            PlatformTransactionManager transactionManager, DispatchProperties properties) {
        this.dispatch = dispatch;
        this.repository = repository;
        this.transactions = new TransactionTemplate(transactionManager);
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${quickcart.dispatch.retry-interval:5s}")
    void scheduled() {
        if (properties.jobsEnabled()) {
            run();
        }
    }

    /** Returns how many assignments got an offer. */
    public int run() {
        Integer offered = transactions.execute(status -> {
            int count = 0;
            for (var assignment : repository.lockSearching(50)) {
                if (dispatch.retrySearch(assignment)) {
                    count++;
                }
            }
            return count;
        });
        return offered == null ? 0 : offered;
    }
}
