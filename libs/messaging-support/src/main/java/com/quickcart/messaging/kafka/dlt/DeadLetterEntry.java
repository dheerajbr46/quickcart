package com.quickcart.messaging.kafka.dlt;

import java.time.Instant;

/**
 * One record on a dead-letter topic, as an operator sees it: where it came from, why it failed, and what has been
 * done about it. {@code status} is PENDING until it is replayed or discarded through {@link DeadLetterAdmin}.
 */
public record DeadLetterEntry(
        String topic, int partition, long offset, String key, Instant deadLetteredAt,
        String originalTopic, Integer originalPartition, Long originalOffset, String consumerGroup,
        String exception, String exceptionMessage,
        String eventId, String eventType,
        /** Set when this record is itself a replay that failed again: the DLT position it was replayed from. */
        String replayedFrom,
        Status status, Instant handledAt, String note) {

    public enum Status {
        PENDING, REPLAYED, DISCARDED
    }

    DeadLetterEntry withAction(Status newStatus, Instant at, String newNote) {
        return new DeadLetterEntry(topic, partition, offset, key, deadLetteredAt, originalTopic, originalPartition,
                originalOffset, consumerGroup, exception, exceptionMessage, eventId, eventType, replayedFrom, newStatus,
                at, newNote);
    }
}
