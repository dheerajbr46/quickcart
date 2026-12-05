package com.quickcart.messaging.outbox;

import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * The relay's own producer. It is not exposed as a KafkaTemplate bean, which would make Boot's
 * default template back off. linger.ms is 0 because the relay waits for each record in turn:
 * any linger would be added to every single send.
 */
public class OutboxProducer implements DisposableBean {

    private final DefaultKafkaProducerFactory<String, String> producerFactory;
    private final KafkaTemplate<String, String> template;

    public OutboxProducer(Map<String, Object> bootProducerConfig) {
        Map<String, Object> config = new HashMap<>(bootProducerConfig);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.put(ProducerConfig.LINGER_MS_CONFIG, 0);
        this.producerFactory = new DefaultKafkaProducerFactory<>(config, new StringSerializer(), new StringSerializer());
        this.template = new KafkaTemplate<>(producerFactory);
    }

    public KafkaTemplate<String, String> template() {
        return template;
    }

    @Override
    public void destroy() {
        producerFactory.destroy();
    }
}
