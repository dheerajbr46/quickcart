package com.quickcart.messaging.kafka;

import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.support.serializer.DelegatingByTypeSerializer;

import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.Topics;

/**
 * Owns the producer that writes to {@code <topic>.DLT}. A failed record's value is either the
 * envelope (the listener threw) or the raw bytes (it could not be deserialized), so the value
 * serializer picks by type.
 */
public class DeadLetterPublisher implements DisposableBean {

    private final DefaultKafkaProducerFactory<String, Object> producerFactory;
    private final DeadLetterPublishingRecoverer recoverer;

    public DeadLetterPublisher(Map<String, Object> producerConfig) {
        Map<Class<?>, org.apache.kafka.common.serialization.Serializer<?>> byType = new HashMap<>();
        byType.put(byte[].class, new ByteArraySerializer());
        byType.put(String.class, new StringSerializer());
        byType.put(EventEnvelope.class, new EnvelopeSerializer());
        this.producerFactory = new DefaultKafkaProducerFactory<>(producerConfig, new StringSerializer(),
                new DelegatingByTypeSerializer(byType));
        // Source topics have 6 partitions, DLTs have 1. Spring's default keeps the source partition
        // number and, because verifyPartition is on by default, drops it after a metadata lookup when
        // the DLT lacks that partition. A negative partition states the intent directly: Kafka chooses.
        this.recoverer = new DeadLetterPublishingRecoverer(new KafkaTemplate<>(producerFactory),
                (record, exception) -> new TopicPartition(Topics.deadLetter(record.topic()), -1));
    }

    public DeadLetterPublishingRecoverer recoverer() {
        return recoverer;
    }

    @Override
    public void destroy() {
        producerFactory.destroy();
    }
}
