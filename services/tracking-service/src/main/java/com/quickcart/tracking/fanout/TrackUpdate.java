package com.quickcart.tracking.fanout;

import java.util.Map;
import java.util.UUID;

/**
 * One change to an order's tracking view, as published on Redis channel {@code track-updates:{orderId}} and pushed
 * to SSE clients as event {@code type}. Deltas, not whole views: each carries its own time, so a client applies
 * them in any order without going backwards.
 */
public record TrackUpdate(UUID orderId, String type, Map<String, Object> data) {

    public static final String STATUS = "status";
    public static final String RIDER = "rider";
    public static final String LOCATION = "location";

    public boolean endsStream() {
        return STATUS.equals(type) && ("DELIVERED".equals(data.get("status")) || "CANCELLED".equals(data.get("status")));
    }
}
