package com.quickcart.ridersimulator.sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.time.Instant;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.random.RandomGenerator;

import org.junit.jupiter.api.Test;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.ridersimulator.sim.SimulatedRider.State;

class SimulatedRiderTest {

    static final GeoPoint STORE = new GeoPoint(17.4401, 78.3489);
    static final GeoPoint ONE_KM_NORTH = new GeoPoint(STORE.lat() + 1000 / Geo.METRES_PER_DEGREE_LAT, STORE.lng());
    static final Duration TICK = Duration.ofMillis(500);

    final FakeWorld world = new FakeWorld();
    final UUID order = UUID.randomUUID();
    Instant now = Instant.parse("2026-12-04T10:00:00Z");

    private Simulation simulation(double acceptRate, double speedMultiplier, RandomGenerator random) {
        return new Simulation(world, world, random, FakeWorld.properties(acceptRate, speedMultiplier));
    }

    private SimulatedRider rider() {
        return new SimulatedRider(1, UUID.randomUUID(), STORE, STORE);
    }

    /** Ticks until the rider reaches {@code state}; returns the simulated time that took. */
    private Duration runUntil(SimulatedRider rider, Simulation sim, State state, int maxTicks) {
        Instant start = now;
        for (int i = 0; i < maxTicks && rider.state() != state; i++) {
            rider.tick(now, sim);
            now = now.plus(TICK);
        }
        assertThat(rider.state()).as("state after %d ticks", maxTicks).isEqualTo(state);
        return Duration.between(start, now);
    }

    @Test
    void fullDelivery_online_accept_rideToStore_pickup_rideToCustomer_deliver() {
        Simulation sim = simulation(0.9, 10, FakeWorld.fixed(0.0));
        SimulatedRider rider = rider();
        runUntil(rider, sim, State.IDLE, 2);

        world.pendingOffer = new Offer(order, STORE, ONE_KM_NORTH);
        runUntil(rider, sim, State.DECIDING, 10);
        runUntil(rider, sim, State.TO_CUSTOMER, 10);            // already at the store: accept, then pick up
        Duration ride = runUntil(rider, sim, State.IDLE, 200);

        assertThat(world.calls).containsExactly("online", "offer", "accept", "pickup", "deliver");
        // 1 km at 20 km/h x 10 = 55.6 m/s -> 18 s
        assertThat(ride.toMillis()).isCloseTo(18_000, within(1_000L));
        assertThat(rider.position()).isEqualTo(ONE_KM_NORTH);
        assertThat(world.pings).filteredOn(p -> order.equals(p.activeOrderId())).hasSizeGreaterThanOrEqualTo(8);
        assertThat(rider.activeOrderId()).isNull();
    }

    @Test
    void restartedWhileHoldingAnAcceptedOrder_resumesToTheStore_thenDelivers() {
        Simulation sim = simulation(0.9, 10, FakeWorld.fixed(0.0));
        SimulatedRider rider = new SimulatedRider(1, UUID.randomUUID(), STORE, ONE_KM_NORTH);   // restarted away from the store
        world.heldAssignment = new Offer(order, STORE, ONE_KM_NORTH, false);

        runUntil(rider, sim, State.TO_STORE, 2);
        assertThat(rider.activeOrderId()).isEqualTo(order);
        runUntil(rider, sim, State.TO_CUSTOMER, 100);
        runUntil(rider, sim, State.IDLE, 100);

        assertThat(world.calls).containsExactly("online", "assignment", "pickup", "deliver");
    }

    @Test
    void restartedAfterPickup_resumesToTheCustomer_withoutPickingUpAgain() {
        Simulation sim = simulation(0.9, 10, FakeWorld.fixed(0.0));
        SimulatedRider rider = rider();
        world.heldAssignment = new Offer(order, STORE, ONE_KM_NORTH, true);

        runUntil(rider, sim, State.TO_CUSTOMER, 2);
        runUntil(rider, sim, State.IDLE, 100);

        assertThat(world.calls).containsExactly("online", "assignment", "deliver");
        assertThat(rider.position()).isEqualTo(ONE_KM_NORTH);
    }

    @Test
    void busyButTheOrderFinishedBeforeTheLookup_staysStartingAndGoesOnlineNextPoll() {
        Simulation sim = simulation(0.9, 10, FakeWorld.fixed(0.0));
        SimulatedRider rider = rider();
        world.heldAssignment = new Offer(order, STORE, ONE_KM_NORTH, false);
        world.assignmentGoneBeforeLookup = true;

        rider.tick(now, sim);
        assertThat(rider.state()).isEqualTo(State.STARTING);

        world.heldAssignment = null;
        now = now.plus(Duration.ofSeconds(2));   // next poll
        rider.tick(now, sim);
        assertThat(rider.state()).isEqualTo(State.IDLE);
    }

    @Test
    void pingsEveryTwoSeconds_onceOnline_neverBefore() {
        Simulation sim = simulation(0.9, 10, FakeWorld.fixed(0.0));
        SimulatedRider rider = rider();
        world.down = true;
        for (int i = 0; i < 4; i++) {
            rider.tick(now, sim);
            now = now.plus(TICK);
        }
        assertThat(rider.state()).isEqualTo(State.STARTING);
        assertThat(world.pings).isEmpty();

        world.down = false;
        for (int i = 0; i < 20; i++) {                      // 10 s
            rider.tick(now, sim);
            now = now.plus(TICK);
        }
        assertThat(rider.state()).isEqualTo(State.IDLE);
        assertThat(world.pings).hasSize(5);
        for (int i = 1; i < world.pings.size(); i++) {
            assertThat(Duration.between(world.pings.get(i - 1).at(), world.pings.get(i).at())).isEqualTo(Duration.ofSeconds(2));
        }
    }

    @Test
    void declines_whenTheDiceSayNo_andNeverRides() {
        Simulation sim = simulation(0.9, 10, FakeWorld.fixed(0.95));
        SimulatedRider rider = rider();
        runUntil(rider, sim, State.IDLE, 2);
        world.pendingOffer = new Offer(order, STORE, ONE_KM_NORTH);

        runUntil(rider, sim, State.DECIDING, 10);
        runUntil(rider, sim, State.IDLE, 20);

        assertThat(world.calls).containsExactly("online", "offer", "decline");
    }

    @Test
    void decidesAfterTheConfiguredDelay() {
        Simulation sim = simulation(1, 10, FakeWorld.fixed(0.5));       // 1 s + 0.5 x 4 s = 3 s
        SimulatedRider rider = rider();
        runUntil(rider, sim, State.IDLE, 2);
        world.pendingOffer = new Offer(order, STORE, ONE_KM_NORTH);
        runUntil(rider, sim, State.DECIDING, 10);

        Duration waited = runUntil(rider, sim, State.TO_STORE, 20);

        assertThat(waited).isBetween(Duration.ofMillis(2_500), Duration.ofMillis(3_500));
    }

    @Test
    void acceptRejected_offerExpired_backToIdle_andPollsAgain() {
        Simulation sim = simulation(1, 10, FakeWorld.fixed(0.0));
        SimulatedRider rider = rider();
        runUntil(rider, sim, State.IDLE, 2);
        world.acceptAllowed = false;
        world.pendingOffer = new Offer(order, STORE, ONE_KM_NORTH);
        runUntil(rider, sim, State.DECIDING, 10);
        runUntil(rider, sim, State.IDLE, 10);

        world.acceptAllowed = true;
        world.pendingOffer = new Offer(UUID.randomUUID(), STORE, ONE_KM_NORTH);
        runUntil(rider, sim, State.TO_CUSTOMER, 20);

        assertThat(world.calls).containsExactly("online", "offer", "accept", "offer", "accept", "pickup");
    }

    @Test
    void dispatchDownMidRide_theRiderWaitsAtTheStoreAndRetries() {
        Simulation sim = simulation(1, 10, FakeWorld.fixed(0.0));
        SimulatedRider rider = new SimulatedRider(1, UUID.randomUUID(), STORE, ONE_KM_NORTH);
        runUntil(rider, sim, State.IDLE, 2);
        world.pendingOffer = new Offer(order, STORE, ONE_KM_NORTH);
        runUntil(rider, sim, State.TO_STORE, 20);
        world.down = true;
        for (int i = 0; i < 100; i++) {
            rider.tick(now, sim);
            now = now.plus(TICK);
        }
        assertThat(rider.state()).isEqualTo(State.TO_STORE);
        assertThat(rider.position()).isEqualTo(STORE);

        world.down = false;
        runUntil(rider, sim, State.TO_CUSTOMER, 2);
    }

    @Test
    void speedMultiplier_scalesTravelTime() {
        Simulation sim = simulation(1, 10, FakeWorld.fixed(0.0));
        sim.setSpeedMultiplier(1);
        SimulatedRider rider = rider();
        runUntil(rider, sim, State.IDLE, 2);
        world.pendingOffer = new Offer(order, STORE, ONE_KM_NORTH);
        runUntil(rider, sim, State.TO_CUSTOMER, 20);

        Duration ride = runUntil(rider, sim, State.IDLE, 1000);

        assertThat(ride.toMillis()).isCloseTo(180_000, within(1_000L));        // 1 km at 20 km/h
        assertThatThrownBy(() -> sim.setSpeedMultiplier(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void idleRiders_wanderButStayNearHome_andDriftBackAfterADelivery() {
        Simulation sim = simulation(1, 10, new SplittableRandom(42));
        GeoPoint farAway = new GeoPoint(STORE.lat() + 3000 / Geo.METRES_PER_DEGREE_LAT, STORE.lng());
        SimulatedRider rider = new SimulatedRider(1, UUID.randomUUID(), STORE, farAway);
        double previous = Double.MAX_VALUE;
        for (int i = 0; i < 2000; i++) {
            rider.tick(now, sim);
            now = now.plus(TICK);
            double fromHome = rider.position().distanceMetresTo(STORE);
            if (previous > 1000) {
                assertThat(fromHome).as("heading home").isLessThanOrEqualTo(previous + 0.001);
            } else {
                assertThat(fromHome).as("tick %d", i).isLessThanOrEqualTo(1000.5);
            }
            previous = fromHome;
        }
        assertThat(previous).isLessThanOrEqualTo(1000.5);
    }

    @Test
    void retiring_idleRiderGoesOffline_busyRiderFinishesFirst() {
        Simulation sim = simulation(1, 10, FakeWorld.fixed(0.0));
        SimulatedRider rider = rider();
        runUntil(rider, sim, State.IDLE, 2);
        world.pendingOffer = new Offer(order, STORE, ONE_KM_NORTH);
        runUntil(rider, sim, State.TO_CUSTOMER, 20);

        rider.retire();
        runUntil(rider, sim, State.RETIRED, 200);

        assertThat(world.calls).containsExactly("online", "offer", "accept", "pickup", "deliver", "offline");
    }
}
