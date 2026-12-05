package com.quickcart.messaging.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.quickcart.contracts.EventEnvelope;

/**
 * Runs a consumer's work at most once per eventId. The dedupe row and the work commit in one
 * transaction: if the work fails, the row rolls back too and a redelivery runs it again.
 */
public class IdempotentHandler {

    private static final Logger log = LoggerFactory.getLogger(IdempotentHandler.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public IdempotentHandler(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    /**
     * If another transaction is processing the same eventId concurrently, the insert waits for it:
     * on commit this call sees a duplicate, on rollback it proceeds.
     *
     * @return true if the work ran, false if the event had already been processed
     */
    public boolean handle(EventEnvelope envelope, Runnable work) {
        Boolean ran = transactions.execute(status -> {
            int inserted = jdbc.update("insert into processed_events (event_id) values (?) on conflict do nothing",
                    envelope.eventId());
            if (inserted == 0) {
                log.debug("Skipping duplicate {} {}", envelope.eventType(), envelope.eventId());
                return false;
            }
            work.run();
            return true;
        });
        return Boolean.TRUE.equals(ran);
    }
}
