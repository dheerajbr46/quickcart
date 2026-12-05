package com.quickcart.tracking.fanout;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.quickcart.messaging.MessagingJson;

/**
 * A consumer only sees its own partitions, but the customer's SSE connection can be on any instance. So the
 * consumer writes Redis first, then publishes here; every instance is subscribed to {@code track-updates:*} and
 * pushes to the streams it holds (docs/services/tracking-service.md, ADR-0013).
 */
@Component
public class TrackPublisher {

    public static final String CHANNEL_PREFIX = "track-updates:";

    private final StringRedisTemplate redis;

    TrackPublisher(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void publish(TrackUpdate update) {
        redis.convertAndSend(CHANNEL_PREFIX + update.orderId(), MessagingJson.MAPPER.writeValueAsString(update));
    }
}
