package com.quickcart.tracking.fanout;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import io.micrometer.core.instrument.MeterRegistry;

/** The SSE streams this instance holds, by order. Thread-safe; dead streams are dropped on the first failed send. */
@Component
public class SseHub {

    private static final Logger log = LoggerFactory.getLogger(SseHub.class);

    private final Map<UUID, Set<SseEmitter>> streams = new ConcurrentHashMap<>();
    private final MeterRegistry meters;

    SseHub(MeterRegistry meters) {
        this.meters = meters;
        meters.gauge("quickcart.tracking.connections", streams, s -> s.values().stream().mapToInt(Set::size).sum());
    }

    public SseEmitter open(UUID orderId, long timeoutMillis) {
        SseEmitter emitter = new SseEmitter(timeoutMillis);
        streams.computeIfAbsent(orderId, id -> ConcurrentHashMap.newKeySet()).add(emitter);
        Runnable remove = () -> remove(orderId, emitter);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(e -> remove.run());
        return emitter;
    }

    /** Pushes to every local stream of the order; a terminal status also ends those streams. */
    public void deliver(TrackUpdate update) {
        Set<SseEmitter> targets = streams.get(update.orderId());
        if (targets == null) {
            return;
        }
        for (SseEmitter emitter : targets) {
            try {
                emitter.send(SseEmitter.event().name(update.type()).data(update.data()));
                meters.counter("quickcart.tracking.pushed", "type", update.type()).increment();
                if (update.endsStream()) {
                    emitter.complete();
                }
            } catch (IOException | IllegalStateException e) {
                log.debug("Dropping stream for {}: {}", update.orderId(), e.toString());
                remove(update.orderId(), emitter);
            }
        }
    }

    @Scheduled(fixedRateString = "${quickcart.tracking.heartbeat-interval:15s}")
    void heartbeat() {
        streams.forEach((orderId, emitters) -> emitters.forEach(emitter -> {
            try {
                emitter.send(SseEmitter.event().comment("heartbeat"));
            } catch (IOException | IllegalStateException e) {
                remove(orderId, emitter);
            }
        }));
    }

    int count(UUID orderId) {
        Set<SseEmitter> set = streams.get(orderId);
        return set == null ? 0 : set.size();
    }

    private void remove(UUID orderId, SseEmitter emitter) {
        streams.computeIfPresent(orderId, (id, set) -> {
            set.remove(emitter);
            return set.isEmpty() ? null : set;
        });
    }
}
