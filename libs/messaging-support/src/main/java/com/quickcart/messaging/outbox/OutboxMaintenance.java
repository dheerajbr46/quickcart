package com.quickcart.messaging.outbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;

import org.springframework.jdbc.core.JdbcTemplate;

/** Deletes rows that are no longer needed, in batches so no single statement holds locks for long. */
public class OutboxMaintenance {

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final int batchSize;

    public OutboxMaintenance(JdbcTemplate jdbc, Clock clock, int batchSize) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    public int deletePublishedOlderThan(Duration age) {
        return deleteInBatches("""
                delete from outbox where id in (
                    select id from outbox where published_at < ? limit ?)
                """, age);
    }

    public int deleteProcessedEventsOlderThan(Duration age) {
        return deleteInBatches("""
                delete from processed_events where event_id in (
                    select event_id from processed_events where processed_at < ? limit ?)
                """, age);
    }

    /** Seconds since the oldest unpublished row was written; 0 when the outbox is empty. */
    public double lagSeconds() {
        Double lag = jdbc.queryForObject("""
                select coalesce(extract(epoch from now() - min(created_at)), 0)
                from outbox where published_at is null
                """, Double.class);
        return lag == null ? 0 : lag;
    }

    private int deleteInBatches(String sql, Duration age) {
        Timestamp cutoff = Timestamp.from(clock.instant().minus(age));
        int total = 0;
        int deleted;
        do {
            deleted = jdbc.update(sql, cutoff, batchSize);
            total += deleted;
        } while (deleted == batchSize);
        return total;
    }
}
