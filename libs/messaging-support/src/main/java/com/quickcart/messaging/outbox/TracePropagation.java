package com.quickcart.messaging.outbox;

import java.util.LinkedHashMap;
import java.util.Map;

import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;

/**
 * Carries the W3C trace context across the outbox. The writer runs inside the request's trace;
 * the relay runs later on a scheduler thread with no trace, so the context is stored with the row
 * and made current again before sending.
 */
final class TracePropagation {

    private static final TextMapPropagator W3C = W3CTraceContextPropagator.getInstance();

    private static final TextMapGetter<Map<String, String>> GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    };

    private TracePropagation() {
    }

    /** Empty when there is no active span (for example, no OpenTelemetry agent). */
    static Map<String, String> capture() {
        Map<String, String> headers = new LinkedHashMap<>();
        W3C.inject(Context.current(), headers, Map::put);
        return headers;
    }

    static Context restore(Map<String, String> headers) {
        return W3C.extract(Context.root(), headers, GETTER);
    }
}
