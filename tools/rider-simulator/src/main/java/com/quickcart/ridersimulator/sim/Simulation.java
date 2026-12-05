package com.quickcart.ridersimulator.sim;

import java.time.Duration;
import java.util.random.RandomGenerator;

import com.quickcart.ridersimulator.config.SimProperties;

/** What every rider shares: the outside world, the dice, the settings (speed can change at runtime). */
public class Simulation {

    private final DispatchApi dispatch;
    private final LocationSink locations;
    private final RandomGenerator random;
    private final SimProperties properties;
    private volatile double speedMultiplier;

    public Simulation(DispatchApi dispatch, LocationSink locations, RandomGenerator random, SimProperties properties) {
        this.dispatch = dispatch;
        this.locations = locations;
        this.random = random;
        this.properties = properties;
        this.speedMultiplier = properties.speedMultiplier();
    }

    public DispatchApi dispatch() {
        return dispatch;
    }

    public LocationSink locations() {
        return locations;
    }

    public RandomGenerator random() {
        return random;
    }

    public SimProperties properties() {
        return properties;
    }

    public double speedMultiplier() {
        return speedMultiplier;
    }

    public void setSpeedMultiplier(double multiplier) {
        if (!(multiplier > 0 && multiplier <= 10_000)) {
            throw new IllegalArgumentException("multiplier must be in (0, 10000]");
        }
        this.speedMultiplier = multiplier;
    }

    double ridingSpeedMetresPerSecond() {
        return properties.speedKmh() / 3.6 * speedMultiplier;
    }

    /** Idle riders amble at a quarter of riding speed. */
    double idleSpeedMetresPerSecond() {
        return ridingSpeedMetresPerSecond() / 4;
    }

    boolean decidesToAccept() {
        return random.nextDouble() < properties.acceptRate();
    }

    Duration decisionDelay() {
        long min = properties.decisionDelayMin().toMillis();
        long max = Math.max(min, properties.decisionDelayMax().toMillis());
        return Duration.ofMillis(min + (long) ((max - min) * random.nextDouble()));
    }
}
