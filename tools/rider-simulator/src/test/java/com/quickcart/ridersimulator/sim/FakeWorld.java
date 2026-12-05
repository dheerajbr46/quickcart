package com.quickcart.ridersimulator.sim;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.random.RandomGenerator;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.ridersimulator.config.SimProperties;

/** Fake dispatch + location sink that record every call. */
class FakeWorld implements DispatchApi, LocationSink {

    record Ping(Instant at, GeoPoint position, UUID activeOrderId) {
    }

    final List<String> calls = new ArrayList<>();
    final List<Ping> pings = new ArrayList<>();
    Offer pendingOffer;
    boolean down;
    boolean acceptAllowed = true;

    static SimProperties properties(double acceptRate, double speedMultiplier) {
        return new SimProperties(1, "http://unused", Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(2),
                acceptRate, Duration.ofSeconds(1), Duration.ofSeconds(5), 20, speedMultiplier, 1000,
                List.of(new GeoPoint(17.4401, 78.3489)),
                new SimProperties.Auth(false, "http://unused", "c", "", "", "rider", Duration.ofSeconds(60)));
    }

    /** Every draw returns the same value: 0 = always accept, decide after the minimum delay, wander nowhere. */
    static RandomGenerator fixed(double value) {
        return new RandomGenerator() {
            @Override
            public long nextLong() {
                return 0;
            }

            @Override
            public double nextDouble() {
                return value;
            }
        };
    }

    private void call(String name) {
        if (down) {
            throw new DispatchUnavailableException("down", null);
        }
        calls.add(name);
    }

    @Override
    public boolean online(UUID riderId) {
        call("online");
        return true;
    }

    @Override
    public boolean offline(UUID riderId) {
        call("offline");
        return true;
    }

    @Override
    public Optional<Offer> offer(UUID riderId) {
        if (down) {
            throw new DispatchUnavailableException("down", null);
        }
        Optional<Offer> offer = Optional.ofNullable(pendingOffer);
        offer.ifPresent(o -> calls.add("offer"));
        return offer;
    }

    @Override
    public boolean accept(UUID riderId, UUID orderId) {
        call("accept");
        pendingOffer = null;
        return acceptAllowed;
    }

    @Override
    public boolean decline(UUID riderId, UUID orderId) {
        call("decline");
        pendingOffer = null;
        return true;
    }

    @Override
    public boolean pickup(UUID riderId, UUID orderId) {
        call("pickup");
        return true;
    }

    @Override
    public boolean deliver(UUID riderId, UUID orderId) {
        call("deliver");
        return true;
    }

    @Override
    public void publish(UUID riderId, GeoPoint at, Instant when, UUID activeOrderId) {
        pings.add(new Ping(when, at, activeOrderId));
    }
}
