package com.quickcart.ridersimulator.sim;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.ridersimulator.config.SimProperties;

import jakarta.annotation.PreDestroy;

/** Owns the riders and ticks them; each tick runs on a virtual thread, so one slow call delays one rider only. */
@Component
public class RiderFleet {

    private static final Logger log = LoggerFactory.getLogger(RiderFleet.class);

    private final Map<Integer, SimulatedRider> riders = new ConcurrentSkipListMap<>();
    private final Simulation simulation;
    private final Clock clock;
    private final ExecutorService ticks = Executors.newVirtualThreadPerTaskExecutor();

    RiderFleet(Simulation simulation, Clock clock) {
        this.simulation = simulation;
        this.clock = clock;
        resize(simulation.properties().riders());
    }

    /** Inverse of {@link #riderId}: the seed ids end in the rider number written in decimal digits. */
    public static int riderNumber(UUID riderId) {
        return Integer.parseInt(riderId.toString().substring(24));
    }

    public static UUID riderId(int number) {
        return UUID.fromString("01954a5e-1000-7000-8000-%012d".formatted(number));
    }

    @Scheduled(fixedRateString = "${quickcart.sim.tick:500ms}")
    void tick() {
        Instant now = clock.instant();
        riders.values().removeIf(rider -> rider.state() == SimulatedRider.State.RETIRED);
        riders.values().forEach(rider -> ticks.execute(() -> rider.tick(now, simulation)));
    }

    /** Riders above {@code count} finish their current order, go offline and leave. */
    public synchronized List<SimulatedRider> resize(int count) {
        if (count < 0 || count > SimProperties.MAX_RIDERS) {
            throw new IllegalArgumentException("count must be in [0, " + SimProperties.MAX_RIDERS + "]");
        }
        List<GeoPoint> stores = simulation.properties().stores();
        for (int n = 1; n <= count; n++) {
            SimulatedRider existing = riders.get(n);
            if (existing == null || existing.state() == SimulatedRider.State.RETIRED) {
                GeoPoint home = stores.get((n - 1) % stores.size());
                riders.put(n, new SimulatedRider(n, riderId(n), home,
                        Geo.around(home, simulation.properties().idleRadiusMetres(), simulation.random())));
            } else {
                existing.unretire();
            }
        }
        riders.forEach((n, rider) -> {
            if (n > count) {
                rider.retire();
            }
        });
        return riders();
    }

    public List<SimulatedRider> riders() {
        return List.copyOf(riders.values());
    }

    @PreDestroy
    void stop() throws InterruptedException {
        ticks.shutdown();
        ticks.awaitTermination(3, TimeUnit.SECONDS);
        for (SimulatedRider rider : riders.values()) {
            if (rider.state() == SimulatedRider.State.IDLE) {
                try {
                    simulation.dispatch().offline(rider.id());
                } catch (RuntimeException e) {
                    log.debug("Rider {} could not go offline: {}", rider.number(), e.getMessage());
                }
            }
        }
    }
}
