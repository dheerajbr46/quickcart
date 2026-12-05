package com.quickcart.dispatch.application;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.geo.Distance;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Component;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.dispatch.config.DispatchProperties;

/**
 * Redis is the index, Postgres the truth. {@code riders:available} (GEO) lists riders believed
 * available; {@code rider:last:{id}} holds the last position with a TTL, so a rider whose app
 * stopped reporting drops out of matching on its own.
 */
@Component
public class RiderIndex {

    static final String AVAILABLE = "riders:available";

    private final StringRedisTemplate redis;
    private final DispatchProperties properties;

    RiderIndex(StringRedisTemplate redis, DispatchProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    public void recordLocation(UUID riderId, GeoPoint at, Instant when) {
        String key = lastKey(riderId);
        redis.opsForHash().putAll(key, Map.of("lat", Double.toString(at.lat()), "lng", Double.toString(at.lng()),
                "at", when.toString()));
        redis.expire(key, properties.locationTtl());
    }

    public Optional<GeoPoint> lastLocation(UUID riderId) {
        Map<Object, Object> last = redis.opsForHash().entries(lastKey(riderId));
        if (last.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new GeoPoint(Double.parseDouble((String) last.get("lat")), Double.parseDouble((String) last.get("lng"))));
    }

    public void markAvailable(UUID riderId, GeoPoint at) {
        redis.opsForGeo().add(AVAILABLE, new Point(at.lng(), at.lat()), riderId.toString());
    }

    public void markUnavailable(UUID riderId) {
        redis.opsForGeo().remove(AVAILABLE, riderId.toString());
    }

    /** Nearest first, within the search radius. */
    public List<UUID> nearest(GeoPoint pickup) {
        var results = redis.opsForGeo().search(AVAILABLE, GeoReference.fromCoordinate(pickup.lng(), pickup.lat()),
                new Distance(properties.searchRadiusMetres() / 1000, Metrics.KILOMETERS),
                GeoSearchCommandArgs.newGeoSearchArgs().sortAscending().limit(properties.maxCandidates()));
        List<UUID> riders = new ArrayList<>();
        if (results != null) {
            results.forEach(result -> riders.add(UUID.fromString(result.getContent().getName())));
        }
        return riders;
    }

    private static String lastKey(UUID riderId) {
        return "rider:last:" + riderId;
    }
}
