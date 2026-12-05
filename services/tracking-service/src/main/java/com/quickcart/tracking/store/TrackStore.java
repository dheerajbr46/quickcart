package com.quickcart.tracking.store;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.quickcart.tracking.config.TrackingProperties;

/**
 * Tracking state in Redis (no database). Every write is idempotent, so redelivered or replayed Kafka messages are
 * harmless without a processed_events table (ADR-0013):
 * <ul>
 * <li>status: compare-and-set on the event time in one Lua script, so a replayed older status never overwrites a
 * newer one (equal times are applied: a duplicate rewrites the same values);</li>
 * <li>rider and location: plain overwrites;</li>
 * <li>{@code rider-order:{riderId}} is deleted only if it still points at the order being released.</li>
 * </ul>
 */
@Component
public class TrackStore {

    private static final RedisScript<Long> APPLY_STATUS = RedisScript.of("""
            local current = redis.call('HGET', KEYS[1], 'statusAt')
            if current and tonumber(current) > tonumber(ARGV[1]) then return 0 end
            redis.call('HSET', KEYS[1], 'statusAt', ARGV[1], 'status', ARGV[2], 'customerId', ARGV[3],
                       'reason', ARGV[4], 'updatedAt', ARGV[5])
            redis.call('PEXPIRE', KEYS[1], ARGV[6])
            return 1
            """, Long.class);

    private static final RedisScript<Long> RELEASE_RIDER = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final Duration ttl;
    private final Duration pushInterval;

    TrackStore(StringRedisTemplate redis, Clock clock, TrackingProperties properties) {
        this.redis = redis;
        this.clock = clock;
        this.ttl = properties.viewTtl();
        this.pushInterval = properties.locationPushInterval();
    }

    static String key(UUID orderId) {
        return "track:" + orderId;
    }

    static String riderKey(UUID riderId) {
        return "rider-order:" + riderId;
    }

    /** @return false if a newer status is already stored (a stale or replayed event) */
    public boolean applyStatus(UUID orderId, String customerId, String status, String reason, Instant at) {
        Long applied = redis.execute(APPLY_STATUS, List.of(key(orderId)), Long.toString(micros(at)), status,
                customerId == null ? "" : customerId, reason == null ? "" : reason, Long.toString(micros(clock.instant())),
                Long.toString(ttl.toMillis()));
        return applied != null && applied == 1;
    }

    public void assignRider(UUID orderId, UUID riderId, int etaSeconds) {
        Instant now = clock.instant();
        redis.opsForHash().putAll(key(orderId), Map.of("riderId", riderId.toString(), "etaSeconds",
                Integer.toString(etaSeconds), "assignedAt", Long.toString(micros(now)), "updatedAt", Long.toString(micros(now))));
        redis.expire(key(orderId), ttl);
        redis.opsForValue().set(riderKey(riderId), orderId.toString(), ttl);
    }

    public void releaseRider(UUID riderId, UUID orderId) {
        redis.execute(RELEASE_RIDER, List.of(riderKey(riderId)), orderId.toString());
    }

    public Optional<UUID> orderOfRider(UUID riderId) {
        return Optional.ofNullable(redis.opsForValue().get(riderKey(riderId))).map(UUID::fromString);
    }

    public void location(UUID orderId, double lat, double lng, Instant at) {
        redis.opsForHash().putAll(key(orderId), Map.of("riderLat", Double.toString(lat), "riderLng", Double.toString(lng),
                "locationAt", Long.toString(micros(at)), "updatedAt", Long.toString(micros(clock.instant()))));
        redis.expire(key(orderId), ttl);
    }

    /** True for the first caller per order per push interval, on any instance (SET NX PX). */
    public boolean tryLocationPush(UUID orderId) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("track-throttle:" + orderId, "1", pushInterval));
    }

    /** True the first time this (order, status) is seen: the notification for it is sent at most once. */
    public boolean firstNotification(UUID orderId, String status) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("notified:" + orderId + ":" + status, "1", Duration.ofDays(2)));
    }

    public Optional<TrackView> find(UUID orderId) {
        Map<Object, Object> h = redis.opsForHash().entries(key(orderId));
        if (h.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new TrackView(orderId, blankToNull(h.get("customerId")), blankToNull(h.get("status")),
                blankToNull(h.get("reason")), instant(h.get("statusAt")), uuid(h.get("riderId")),
                h.get("etaSeconds") == null ? null : Integer.valueOf((String) h.get("etaSeconds")), instant(h.get("assignedAt")),
                dbl(h.get("riderLat")), dbl(h.get("riderLng")), instant(h.get("locationAt")), instant(h.get("updatedAt"))));
    }

    private static long micros(Instant at) {
        return at.getEpochSecond() * 1_000_000 + at.getNano() / 1_000;
    }

    private static Instant instant(Object micros) {
        if (micros == null) {
            return null;
        }
        long value = Long.parseLong((String) micros);
        return Instant.ofEpochSecond(Math.floorDiv(value, 1_000_000), Math.floorMod(value, 1_000_000) * 1_000L);
    }

    private static String blankToNull(Object value) {
        return value == null || ((String) value).isEmpty() ? null : (String) value;
    }

    private static UUID uuid(Object value) {
        return value == null ? null : UUID.fromString((String) value);
    }

    private static Double dbl(Object value) {
        return value == null ? null : Double.valueOf((String) value);
    }
}
