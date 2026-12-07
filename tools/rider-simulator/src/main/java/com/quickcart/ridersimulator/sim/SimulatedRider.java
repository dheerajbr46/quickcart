package com.quickcart.ridersimulator.sim;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.quickcart.contracts.GeoPoint;

/**
 * One rider as a state machine, advanced by {@link #tick}. All I/O goes through {@link Simulation}, so the
 * whole lifecycle is unit-testable with fakes and a hand-driven clock.
 *
 * <pre>
 * STARTING --online--> IDLE --offer--> DECIDING --accept--> TO_STORE --pickup--> TO_CUSTOMER --deliver--> IDLE
 *     |  busy (409): resume the order dispatch says it holds --------^ (or TO_CUSTOMER if already picked up)
 *                        ^                 |decline/409            |409 (cancelled)
 *                        +-----------------+-------------------------+
 * </pre>
 * A failed call (dispatch down) leaves the state as it is; the next tick retries.
 */
public final class SimulatedRider {

    public enum State {
        STARTING, IDLE, DECIDING, TO_STORE, TO_CUSTOMER, RETIRED
    }

    private static final Logger log = LoggerFactory.getLogger(SimulatedRider.class);

    private final int number;
    private final UUID id;
    private final GeoPoint home;
    private final ReentrantLock lock = new ReentrantLock();

    private volatile State state = State.STARTING;
    private volatile GeoPoint position;
    private volatile Offer offer;
    private volatile boolean retiring;
    private GeoPoint wanderTarget;
    private boolean willAccept;
    private Instant decideAt;
    private Instant nextPoll = Instant.MIN;
    private Instant nextPing = Instant.MIN;
    private Instant lastTick;

    public SimulatedRider(int number, UUID id, GeoPoint home, GeoPoint start) {
        this.number = number;
        this.id = id;
        this.home = home;
        this.position = start;
    }

    /** Returns false if the previous tick is still running (a slow HTTP call): this one is skipped. */
    public boolean tick(Instant now, Simulation sim) {
        if (!lock.tryLock()) {
            return false;
        }
        try {
            step(now, sim);
        } catch (DispatchUnavailableException e) {
            log.debug("Rider {} in {}: dispatch unavailable, retrying next tick ({})", number, state, e.getMessage());
        } finally {
            lock.unlock();
        }
        return true;
    }

    private void step(Instant now, Simulation sim) {
        double seconds = lastTick == null ? 0 : Duration.between(lastTick, now).toNanos() / 1e9;
        lastTick = now;
        DispatchApi dispatch = sim.dispatch();
        switch (state) {
            case STARTING -> {
                if (retiring) {
                    state = State.RETIRED;
                } else if (!now.isBefore(nextPoll)) {
                    nextPoll = now.plus(sim.properties().pollInterval());
                    if (dispatch.online(id)) {
                        state = State.IDLE;
                        nextPing = now;
                        nextPoll = now;
                    } else {
                        resume(now, dispatch);
                    }
                }
            }
            case IDLE -> {
                if (retiring) {
                    dispatch.offline(id);
                    state = State.RETIRED;
                    return;
                }
                wander(seconds, sim);
                if (!now.isBefore(nextPoll)) {
                    nextPoll = now.plus(sim.properties().pollInterval());
                    Optional<Offer> found = dispatch.offer(id);
                    if (found.isPresent()) {
                        offer = found.get();
                        willAccept = sim.decidesToAccept();
                        decideAt = now.plus(sim.decisionDelay());
                        state = State.DECIDING;
                    }
                }
            }
            case DECIDING -> {
                wander(seconds, sim);
                if (!now.isBefore(decideAt)) {
                    if (willAccept && dispatch.accept(id, offer.orderId())) {
                        state = State.TO_STORE;
                    } else {
                        if (!willAccept) {
                            dispatch.decline(id, offer.orderId());
                        }
                        backToIdle(now);
                    }
                }
            }
            case TO_STORE -> {
                position = Geo.toward(position, offer.pickup(), sim.ridingSpeedMetresPerSecond() * seconds);
                if (position.equals(offer.pickup())) {
                    if (dispatch.pickup(id, offer.orderId())) {
                        state = State.TO_CUSTOMER;
                    } else {
                        backToIdle(now);   // cancelled while we were on the way
                    }
                }
            }
            case TO_CUSTOMER -> {
                position = Geo.toward(position, offer.dropoff(), sim.ridingSpeedMetresPerSecond() * seconds);
                if (position.equals(offer.dropoff())) {
                    dispatch.deliver(id, offer.orderId());
                    backToIdle(now);
                }
            }
            case RETIRED -> {
                return;
            }
        }
        if (state != State.STARTING && state != State.RETIRED && !now.isBefore(nextPing)) {
            nextPing = now.plus(sim.properties().pingInterval());
            sim.locations().publish(id, position, now, activeOrderId());
        }
    }

    /**
     * Dispatch says this rider is busy: the simulator restarted while the rider held an order. Carry on with it,
     * to the store or, if already picked up, to the customer. (Before: the rider retried going online forever.)
     */
    private void resume(Instant now, DispatchApi dispatch) {
        Optional<Offer> held = dispatch.currentAssignment(id);
        if (held.isEmpty()) {
            log.warn("Rider {} cannot go online (dispatch says it is busy) and holds no order; retrying", number);
            return;   // finished or cancelled in between: the next poll goes online
        }
        offer = held.get();
        state = offer.pickedUp() ? State.TO_CUSTOMER : State.TO_STORE;
        nextPing = now;
        log.info("Rider {} resumes order {} ({})", number, offer.orderId(), offer.pickedUp() ? "to the customer" : "to the store");
    }

    private void wander(double seconds, Simulation sim) {
        if (wanderTarget == null || position.equals(wanderTarget)) {
            wanderTarget = Geo.around(home, sim.properties().idleRadiusMetres(), sim.random());
        }
        position = Geo.toward(position, wanderTarget, sim.idleSpeedMetresPerSecond() * seconds);
    }

    private void backToIdle(Instant now) {
        offer = null;
        wanderTarget = null;
        state = State.IDLE;
        nextPoll = now;
    }

    /** Busy riders finish their order first. */
    public void retire() {
        retiring = true;
    }

    public void unretire() {
        retiring = false;
    }

    public UUID activeOrderId() {
        Offer current = offer;
        State now = state;
        return current != null && (now == State.TO_STORE || now == State.TO_CUSTOMER) ? current.orderId() : null;
    }

    public int number() {
        return number;
    }

    public UUID id() {
        return id;
    }

    public GeoPoint home() {
        return home;
    }

    public State state() {
        return state;
    }

    public GeoPoint position() {
        return position;
    }
}
