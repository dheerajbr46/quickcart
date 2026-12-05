package com.quickcart.tracking.fanout;

import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.support.TaskExecutorAdapter;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import com.quickcart.messaging.MessagingJson;

@Configuration(proxyBeanMethods = false)
class FanoutConfig {

    private static final Logger log = LoggerFactory.getLogger(FanoutConfig.class);

    /**
     * Every instance subscribes to every order's channel and keeps only what it has streams for. Messages are
     * handled on ONE thread, so pushes keep Redis's publish order (the default executor would race them).
     */
    @Bean
    RedisMessageListenerContainer trackUpdatesListener(RedisConnectionFactory connections, SseHub hub) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connections);
        container.setTaskExecutor(new TaskExecutorAdapter(Executors.newSingleThreadExecutor(
                Thread.ofPlatform().name("track-fanout").daemon().factory())));
        container.addMessageListener((message, pattern) -> {
            try {
                hub.deliver(MessagingJson.MAPPER.readValue(message.getBody(), TrackUpdate.class));
            } catch (RuntimeException e) {
                log.warn("Bad message on {}: {}", new String(message.getChannel()), e.toString());
            }
        }, new PatternTopic(TrackPublisher.CHANNEL_PREFIX + "*"));
        return container;
    }
}
