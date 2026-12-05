package com.quickcart.messaging.kafka.dlt;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.KafkaHeaders;

import com.quickcart.contracts.Topics;
import com.quickcart.messaging.MessagingJson;
import com.quickcart.messaging.kafka.dlt.DeadLetterEntry.Status;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Inspect, replay and discard dead-lettered messages of this service (ADR-0011).
 *
 * <p>A service's dead-letter topics are those of the topics its own {@code @KafkaListener}s consume, and only records
 * its own consumer groups failed are shown. Replay sends the original bytes, key and headers back to the original
 * topic (same key, so the same partition), <em>then</em> records the action. A crash between the two, or two people
 * replaying at once, sends it twice; consumers dedupe on eventId, so the second copy is a no-op. Recording first and
 * sending second could instead mark a message replayed that never was — the worse failure.
 */
public class DeadLetterAdmin {

    private static final Logger log = LoggerFactory.getLogger(DeadLetterAdmin.class);
    static final String REPLAYED_FROM = "quickcart_replayed_from";
    private static final int MAX_MESSAGE = 300;

    private final DeadLetterReader reader;
    private final KafkaTemplate<String, byte[]> producer;
    private final JdbcTemplate jdbc;
    private final KafkaListenerEndpointRegistry listeners;
    private final MeterRegistry meters;

    DeadLetterAdmin(DeadLetterReader reader, KafkaTemplate<String, byte[]> producer, JdbcTemplate jdbc,
            KafkaListenerEndpointRegistry listeners, MeterRegistry meters) {
        this.reader = reader;
        this.producer = producer;
        this.jdbc = jdbc;
        this.listeners = listeners;
        this.meters = meters;
    }

    /** Dead-letter topic → this service's consumer groups that read its source topic. */
    public Map<String, Set<String>> deadLetterTopics() {
        Map<String, Set<String>> topics = new TreeMap<>();
        for (MessageListenerContainer container : listeners.getListenerContainers()) {
            String[] sources = container.getContainerProperties().getTopics();
            if (sources == null) {
                continue;
            }
            for (String source : sources) {
                topics.computeIfAbsent(Topics.deadLetter(source), t -> new TreeSet<>()).add(container.getGroupId());
            }
        }
        return topics;
    }

    public List<DeadLetterEntry> list(Optional<Status> status) {
        List<DeadLetterEntry> entries = new ArrayList<>();
        deadLetterTopics().keySet().forEach(topic -> entries.addAll(entries(topic)));
        return status.map(s -> entries.stream().filter(e -> e.status() == s).toList()).orElse(entries);
    }

    public DeadLetterEntry replay(String topic, int partition, long offset) {
        ConsumerRecord<String, byte[]> record = find(topic, partition, offset);
        requirePending(topic, partition, offset);
        String target = originalTopic(record);
        ProducerRecord<String, byte[]> copy = new ProducerRecord<>(target, null, record.key(), record.value());
        for (Header header : record.headers()) {
            if (!header.key().startsWith(KafkaHeaders.PREFIX + "dlt-")) {
                copy.headers().add(header);
            }
        }
        copy.headers().remove(REPLAYED_FROM);
        copy.headers().add(REPLAYED_FROM, position(topic, partition, offset).getBytes(StandardCharsets.UTF_8));
        RecordMetadata sent = send(copy);
        String note = "replayed to " + target + "-" + sent.partition() + "@" + sent.offset();
        record(topic, partition, offset, Status.REPLAYED, note);
        meters.counter("quickcart.dlt.replayed", "topic", target).increment();
        log.info("Dead letter {} {}", position(topic, partition, offset), note);
        return entry(record).withAction(Status.REPLAYED, Instant.now(), note);
    }

    public DeadLetterEntry discard(String topic, int partition, long offset, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new DeadLetterException(400, "REASON_REQUIRED", "Discarding needs a reason, for the audit trail");
        }
        ConsumerRecord<String, byte[]> record = find(topic, partition, offset);
        requirePending(topic, partition, offset);
        record(topic, partition, offset, Status.DISCARDED, reason);
        meters.counter("quickcart.dlt.discarded", "topic", originalTopic(record)).increment();
        log.warn("Dead letter {} discarded: {}", position(topic, partition, offset), reason);
        return entry(record).withAction(Status.DISCARDED, Instant.now(), reason);
    }

    /** Replays every PENDING record of one dead-letter topic, oldest first. */
    public List<DeadLetterEntry> replayPending(String topic) {
        requireOwned(topic);
        List<DeadLetterEntry> replayed = new ArrayList<>();
        for (DeadLetterEntry entry : entries(topic)) {
            if (entry.status() == Status.PENDING) {
                replayed.add(replay(topic, entry.partition(), entry.offset()));
            }
        }
        return replayed;
    }

    private List<DeadLetterEntry> entries(String topic) {
        Set<String> groups = deadLetterTopics().getOrDefault(topic, Set.of());
        Map<String, Action> actions = actions(topic);
        List<DeadLetterEntry> entries = new ArrayList<>();
        for (ConsumerRecord<String, byte[]> record : reader.readAll(topic)) {
            String group = header(record, KafkaHeaders.DLT_ORIGINAL_CONSUMER_GROUP);
            if (group != null && !groups.contains(group)) {
                continue;   // another service's failure on a topic we both consume
            }
            DeadLetterEntry entry = entry(record);
            Action action = actions.get(record.partition() + "@" + record.offset());
            entries.add(action == null ? entry : entry.withAction(action.status(), action.at(), action.note()));
        }
        entries.sort(Comparator.comparingInt(DeadLetterEntry::partition).thenComparingLong(DeadLetterEntry::offset));
        return entries;
    }

    private ConsumerRecord<String, byte[]> find(String topic, int partition, long offset) {
        requireOwned(topic);
        Set<String> groups = deadLetterTopics().get(topic);
        return reader.readAll(topic).stream()
                .filter(r -> r.partition() == partition && r.offset() == offset)
                .filter(r -> {
                    String group = header(r, KafkaHeaders.DLT_ORIGINAL_CONSUMER_GROUP);
                    return group == null || groups.contains(group);
                })
                .findFirst()
                .orElseThrow(() -> new DeadLetterException(404, "DLT_RECORD_NOT_FOUND",
                        "No dead letter of this service at " + position(topic, partition, offset)));
    }

    private void requireOwned(String topic) {
        if (!deadLetterTopics().containsKey(topic)) {
            throw new DeadLetterException(404, "UNKNOWN_DLT_TOPIC",
                    topic + " is not a dead-letter topic of this service; known: " + deadLetterTopics().keySet());
        }
    }

    private void requirePending(String topic, int partition, long offset) {
        Action action = actions(topic).get(partition + "@" + offset);
        if (action != null) {
            throw new DeadLetterException(409, "ALREADY_HANDLED",
                    position(topic, partition, offset) + " was already " + action.status() + " at " + action.at());
        }
    }

    private RecordMetadata send(ProducerRecord<String, byte[]> record) {
        try {
            return producer.send(record).get(10, TimeUnit.SECONDS).getRecordMetadata();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DeadLetterException(503, "REPLAY_FAILED", "Interrupted while replaying");
        } catch (ExecutionException | TimeoutException e) {
            throw new DeadLetterException(503, "REPLAY_FAILED", "Kafka did not accept the replay: " + e.getMessage());
        }
    }

    private void record(String topic, int partition, long offset, Status status, String note) {
        // on conflict: someone replayed it concurrently; their row stands, the duplicate send is deduped downstream.
        jdbc.update("""
                insert into dead_letter_action (dlt_topic, dlt_partition, dlt_offset, action, note)
                values (?, ?, ?, ?, ?) on conflict do nothing
                """, topic, partition, offset, status.name(), note);
    }

    private Map<String, Action> actions(String topic) {
        Map<String, Action> actions = new LinkedHashMap<>();
        jdbc.query("select dlt_partition, dlt_offset, action, note, acted_at from dead_letter_action where dlt_topic = ?",
                rs -> {
                    actions.put(rs.getInt(1) + "@" + rs.getLong(2), new Action(Status.valueOf(rs.getString(3)),
                            rs.getString(4), rs.getTimestamp(5).toInstant()));
                }, topic);
        return actions;
    }

    private record Action(Status status, String note, Instant at) {
    }

    private static DeadLetterEntry entry(ConsumerRecord<String, byte[]> record) {
        String exception = header(record, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN);
        if (exception == null) {
            exception = header(record, KafkaHeaders.DLT_EXCEPTION_FQCN);
        }
        String message = header(record, KafkaHeaders.DLT_EXCEPTION_MESSAGE);
        if (message != null && message.length() > MAX_MESSAGE) {
            message = message.substring(0, MAX_MESSAGE) + "…";
        }
        String eventId = null;
        String eventType = null;
        try {
            var json = MessagingJson.MAPPER.readTree(record.value());
            eventId = json.path("eventId").isMissingNode() ? null : json.path("eventId").asString();
            eventType = json.path("eventType").isMissingNode() ? null : json.path("eventType").asString();
        } catch (RuntimeException e) {
            // not JSON: it was dead-lettered because it could not be deserialized
        }
        return new DeadLetterEntry(record.topic(), record.partition(), record.offset(), record.key(),
                Instant.ofEpochMilli(record.timestamp()), originalTopic(record),
                number(record, KafkaHeaders.DLT_ORIGINAL_PARTITION) == null ? null
                        : number(record, KafkaHeaders.DLT_ORIGINAL_PARTITION).intValue(),
                number(record, KafkaHeaders.DLT_ORIGINAL_OFFSET), header(record, KafkaHeaders.DLT_ORIGINAL_CONSUMER_GROUP),
                exception, message, eventId, eventType, header(record, REPLAYED_FROM), Status.PENDING, null, null);
    }

    private static String originalTopic(ConsumerRecord<String, byte[]> record) {
        String original = header(record, KafkaHeaders.DLT_ORIGINAL_TOPIC);
        if (original != null) {
            return original;
        }
        String topic = record.topic();
        return topic.endsWith(Topics.deadLetter("")) ? topic.substring(0, topic.length() - Topics.deadLetter("").length()) : topic;
    }

    private static String header(ConsumerRecord<String, byte[]> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null || header.value() == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    /** Spring writes the original partition as a 4-byte int and offsets/timestamps as 8-byte longs. */
    private static Long number(ConsumerRecord<String, byte[]> record, String name) {
        Header header = record.headers().lastHeader(name);
        if (header == null || header.value() == null) {
            return null;
        }
        byte[] bytes = header.value();
        return switch (bytes.length) {
            case 4 -> (long) ByteBuffer.wrap(bytes).getInt();
            case 8 -> ByteBuffer.wrap(bytes).getLong();
            default -> null;
        };
    }

    private static String position(String topic, int partition, long offset) {
        return topic + "-" + partition + "@" + offset;
    }
}
