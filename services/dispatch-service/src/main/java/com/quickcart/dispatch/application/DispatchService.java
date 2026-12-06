package com.quickcart.dispatch.application;

import java.time.Clock;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.quickcart.contracts.AssignRider;
import com.quickcart.contracts.AssignmentCancelled;
import com.quickcart.contracts.CancelAssignment;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.OrderDelivered;
import com.quickcart.contracts.OrderPickedUp;
import com.quickcart.contracts.RiderAssigned;
import com.quickcart.contracts.RiderAssignmentFailed;
import com.quickcart.contracts.Topics;
import com.quickcart.dispatch.config.DispatchProperties;
import com.quickcart.dispatch.domain.Assignment;
import com.quickcart.dispatch.domain.AssignmentStatus;
import com.quickcart.dispatch.domain.DispatchException;
import com.quickcart.dispatch.domain.DispatchException.Kind;
import com.quickcart.dispatch.domain.Eta;
import com.quickcart.dispatch.domain.RiderStatus;
import com.quickcart.dispatch.persistence.DispatchRepository;
import com.quickcart.messaging.Ids;
import com.quickcart.messaging.outbox.IdempotentHandler;
import com.quickcart.messaging.outbox.OutboxWriter;

import io.micrometer.core.instrument.MeterRegistry;

/** Assignment lifecycle: AssignRider → offers → accept → pickup → deliver; CancelAssignment as compensation. */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);
    static final String NO_RIDERS_AVAILABLE = "NO_RIDERS_AVAILABLE";

    private final DispatchRepository repository;
    private final RiderIndex riders;
    private final OutboxWriter outbox;
    private final IdempotentHandler idempotent;
    private final DispatchProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;

    DispatchService(DispatchRepository repository, RiderIndex riders, OutboxWriter outbox, IdempotentHandler idempotent,
            DispatchProperties properties, Clock clock, MeterRegistry meters) {
        this.repository = repository;
        this.riders = riders;
        this.outbox = outbox;
        this.idempotent = idempotent;
        this.properties = properties;
        this.clock = clock;
        this.meters = meters;
    }

    public void assign(EventEnvelope envelope, AssignRider command) {
        idempotent.handle(envelope, () -> {
            var existing = repository.findByOrderId(command.orderId());
            if (existing.isPresent()) {
                reemit(existing.get());
                return;
            }
            UUID id = Ids.newId();
            repository.insertAssignment(id, command.orderId(), command.storeId(), command.pickup(), command.dropoff(),
                    clock.instant().plus(properties.searchTimeout()));
            tryOffer(repository.findByOrderId(command.orderId()).orElseThrow());
        });
    }

    /**
     * Offers the assignment to the nearest available rider not tried before. Runs in the caller's
     * transaction. Returns false if nobody could be claimed (the assignment stays SEARCHING).
     */
    public boolean tryOffer(Assignment assignment) {
        Set<UUID> tried = repository.triedRiders(assignment.id());
        for (UUID riderId : riders.nearest(assignment.pickup())) {
            if (tried.contains(riderId)) {
                continue;
            }
            if (riders.lastLocation(riderId).isEmpty()) {   // stopped reporting: stale index entry
                riders.markUnavailable(riderId);
                continue;
            }
            if (!repository.claimRider(riderId, assignment.orderId())) {
                // Taken by a concurrent assignment, or the index was behind the database.
                if (repository.riderStatus(riderId).filter(s -> s == RiderStatus.AVAILABLE).isEmpty()) {
                    riders.markUnavailable(riderId);
                }
                meters.counter("quickcart.dispatch.claim_lost").increment();
                continue;
            }
            repository.markOffered(assignment.id(), riderId, clock.instant().plus(properties.offerTtl()));
            repository.logOffer(assignment.id(), riderId, "OFFERED");
            riders.markUnavailable(riderId);
            meters.counter("quickcart.dispatch.offers").increment();
            return true;
        }
        return false;
    }

    @Transactional
    public Assignment accept(UUID riderId, UUID orderId) {
        Assignment assignment = owned(riderId, orderId);
        if (assignment.status() == AssignmentStatus.ASSIGNED) {
            return assignment;   // a retry after a lost response: already this rider's (ADR-0015, bug-log B36)
        }
        if (assignment.status() != AssignmentStatus.OFFERED || assignment.offerExpiresAt() == null
                || !assignment.offerExpiresAt().isAfter(clock.instant())) {
            throw conflict("OFFER_NOT_AVAILABLE", "No open offer for order " + orderId);
        }
        repository.setAssignmentStatus(assignment.id(), EnumSet.of(AssignmentStatus.OFFERED), AssignmentStatus.ASSIGNED, false);
        repository.setRiderStatus(riderId, EnumSet.of(RiderStatus.OFFERED), RiderStatus.ASSIGNED, orderId);
        repository.logOffer(assignment.id(), riderId, "ACCEPTED");
        GeoPoint riderAt = riders.lastLocation(riderId).orElse(null);
        int eta = Eta.seconds(riderAt, assignment.pickup(), assignment.dropoff(), properties.riderSpeedKmh());
        publish(orderId, new RiderAssigned(orderId, riderId, eta));
        return repository.findByOrderId(orderId).orElseThrow();
    }

    @Transactional
    public void decline(UUID riderId, UUID orderId) {
        Assignment assignment = owned(riderId, orderId);
        if (assignment.status() != AssignmentStatus.OFFERED) {
            throw conflict("OFFER_NOT_AVAILABLE", "No open offer for order " + orderId);
        }
        repository.setAssignmentStatus(assignment.id(), EnumSet.of(AssignmentStatus.OFFERED), AssignmentStatus.SEARCHING, true);
        repository.logOffer(assignment.id(), riderId, "DECLINED");
        freeRider(riderId, RiderStatus.OFFERED);
        searchOrFail(repository.findByOrderId(orderId).orElseThrow());
    }

    /**
     * Offer expiry: the rider did not answer in time. Rider back to AVAILABLE, TIMEOUT logged (so this rider is not
     * asked again), assignment SEARCHING, next nearest rider offered. A rider accepting at the same moment either
     * holds the row lock (we skip it this pass, then their accept fails the expiry check) or finds it SEARCHING (409).
     * Returns false if the offer was not expired or the row was busy.
     */
    @Transactional
    public boolean expireOffer(UUID orderId) {
        Assignment assignment = repository.lockIfStatus(orderId, AssignmentStatus.OFFERED).orElse(null);
        if (assignment == null || assignment.offerExpiresAt() == null || assignment.offerExpiresAt().isAfter(clock.instant())) {
            return false;
        }
        UUID riderId = assignment.riderId();
        repository.setAssignmentStatus(assignment.id(), EnumSet.of(AssignmentStatus.OFFERED), AssignmentStatus.SEARCHING, true);
        repository.logOffer(assignment.id(), riderId, "TIMEOUT");
        freeRider(riderId, RiderStatus.OFFERED);
        meters.counter("quickcart.dispatch.offers_expired").increment();
        searchOrFail(repository.findByOrderId(orderId).orElseThrow());
        return true;
    }

    /** Retry job, one assignment per transaction. Returns what happened; SKIPPED if it is no longer SEARCHING or busy. */
    @Transactional
    public SearchOutcome retrySearch(UUID orderId) {
        return repository.lockIfStatus(orderId, AssignmentStatus.SEARCHING).map(this::searchOrFail).orElse(SearchOutcome.SKIPPED);
    }

    public enum SearchOutcome {
        OFFERED, WAITING, FAILED, SKIPPED
    }

    /**
     * Past the search deadline → FAILED + {@code RiderAssignmentFailed(NO_RIDERS_AVAILABLE)}, and the saga cancels the
     * order. Otherwise offer to the next rider. Caller holds the assignment's row lock (or just created it).
     */
    private SearchOutcome searchOrFail(Assignment assignment) {
        if (!assignment.searchDeadline().isAfter(clock.instant())) {
            if (repository.setAssignmentStatus(assignment.id(), EnumSet.of(AssignmentStatus.SEARCHING), AssignmentStatus.FAILED, true)) {
                publish(assignment.orderId(), new RiderAssignmentFailed(assignment.orderId(), NO_RIDERS_AVAILABLE));
                meters.counter("quickcart.dispatch.assignments_failed").increment();
                log.warn("No rider for order {} within the search deadline", assignment.orderId());
                return SearchOutcome.FAILED;
            }
            return SearchOutcome.SKIPPED;
        }
        return tryOffer(assignment) ? SearchOutcome.OFFERED : SearchOutcome.WAITING;
    }

    @Transactional
    public void pickup(UUID riderId, UUID orderId) {
        Assignment assignment = owned(riderId, orderId);
        if (assignment.status() == AssignmentStatus.PICKED_UP) {
            return;   // retry (ADR-0015): no second OrderPickedUp
        }
        if (assignment.status() != AssignmentStatus.ASSIGNED) {
            throw conflict("INVALID_STATE", "Order " + orderId + " is " + assignment.status());
        }
        repository.setAssignmentStatus(assignment.id(), EnumSet.of(AssignmentStatus.ASSIGNED), AssignmentStatus.PICKED_UP, false);
        publish(orderId, new OrderPickedUp(orderId, riderId, clock.instant()));
    }

    @Transactional
    public void deliver(UUID riderId, UUID orderId) {
        Assignment assignment = owned(riderId, orderId);
        if (assignment.status() == AssignmentStatus.DELIVERED) {
            return;   // retry (ADR-0015): no second OrderDelivered, the rider is already free
        }
        if (assignment.status() != AssignmentStatus.PICKED_UP) {
            throw conflict("INVALID_STATE", "Order " + orderId + " is " + assignment.status());
        }
        repository.setAssignmentStatus(assignment.id(), EnumSet.of(AssignmentStatus.PICKED_UP), AssignmentStatus.DELIVERED, false);
        freeRider(riderId, RiderStatus.ASSIGNED);
        publish(orderId, new OrderDelivered(orderId, riderId, clock.instant()));
    }

    /**
     * Compensation. Acknowledged with AssignmentCancelled when there is nothing (left) to cancel. Refused once the
     * rider has the goods (ADR-0016, B39): the saga's cancel raced a pickup whose events it has not seen yet, so
     * we re-announce what happened instead (OrderPickedUp, and OrderDelivered if so) and the saga goes forward.
     * Acknowledging here made the saga void the payment for groceries already handed over.
     */
    public void cancel(EventEnvelope envelope, CancelAssignment command) {
        idempotent.handle(envelope, () -> {
            Assignment assignment = repository.lockByOrderId(command.orderId()).orElse(null);
            UUID riderId = assignment == null ? null : assignment.riderId();
            if (assignment != null) {
                switch (assignment.status()) {
                    case SEARCHING, OFFERED, ASSIGNED -> {
                        repository.setAssignmentStatus(assignment.id(),
                                EnumSet.of(AssignmentStatus.SEARCHING, AssignmentStatus.OFFERED, AssignmentStatus.ASSIGNED),
                                AssignmentStatus.CANCELLED, false);
                        if (riderId != null) {
                            freeRider(riderId, assignment.status() == AssignmentStatus.OFFERED ? RiderStatus.OFFERED : RiderStatus.ASSIGNED);
                        }
                    }
                    case PICKED_UP, DELIVERED -> {
                        log.warn("CancelAssignment for order {} refused: already {}; re-announcing", command.orderId(),
                                assignment.status());
                        meters.counter("quickcart.dispatch.cancel_refused", "status", assignment.status().name()).increment();
                        // Times are when we re-announce: the originals are on their way, and the saga ignores the
                        // second copy of each (STALE).
                        publish(command.orderId(), new OrderPickedUp(command.orderId(), riderId, clock.instant()));
                        if (assignment.status() == AssignmentStatus.DELIVERED) {
                            publish(command.orderId(), new OrderDelivered(command.orderId(), riderId, clock.instant()));
                        }
                        return;
                    }
                    default -> {
                    }
                }
            }
            publish(command.orderId(), new AssignmentCancelled(command.orderId(), riderId));
        });
    }

    @Transactional
    public void goOnline(UUID riderId) {
        if (!repository.setRiderStatus(riderId, EnumSet.of(RiderStatus.OFFLINE, RiderStatus.AVAILABLE), RiderStatus.AVAILABLE, null)) {
            requireRider(riderId);
            throw conflict("INVALID_STATE", "Rider " + riderId + " is busy");
        }
        riders.lastLocation(riderId).ifPresent(at -> riders.markAvailable(riderId, at));
    }

    @Transactional
    public void goOffline(UUID riderId) {
        if (!repository.setRiderStatus(riderId, EnumSet.of(RiderStatus.OFFLINE, RiderStatus.AVAILABLE), RiderStatus.OFFLINE, null)) {
            requireRider(riderId);
            throw conflict("INVALID_STATE", "Rider " + riderId + " has an order");
        }
        riders.markUnavailable(riderId);
    }

    /** Location pings: last position always; the GEO index only while the database says AVAILABLE. */
    public void recordLocation(UUID riderId, GeoPoint at, Instant when) {
        RiderStatus status = repository.riderStatus(riderId).orElse(null);
        if (status == null) {
            meters.counter("quickcart.dispatch.unknown_rider").increment();
            return;
        }
        riders.recordLocation(riderId, at, when);
        if (status == RiderStatus.AVAILABLE) {
            riders.markAvailable(riderId, at);
        }
    }

    private void reemit(Assignment assignment) {
        switch (assignment.status()) {
            case ASSIGNED, PICKED_UP, DELIVERED -> publish(assignment.orderId(), new RiderAssigned(assignment.orderId(),
                    assignment.riderId(), Eta.seconds(null, assignment.pickup(), assignment.dropoff(), properties.riderSpeedKmh())));
            case FAILED -> publish(assignment.orderId(), new RiderAssignmentFailed(assignment.orderId(), NO_RIDERS_AVAILABLE));
            default -> {   // still searching / offered / cancelled: the outcome is announced when it happens
            }
        }
    }

    private void freeRider(UUID riderId, RiderStatus from) {
        repository.setRiderStatus(riderId, EnumSet.of(from), RiderStatus.AVAILABLE, null);
        riders.lastLocation(riderId).ifPresent(at -> riders.markAvailable(riderId, at));
    }

    private Assignment owned(UUID riderId, UUID orderId) {
        Assignment assignment = repository.lockByOrderId(orderId)
                .orElseThrow(() -> new DispatchException(Kind.NOT_FOUND, "ASSIGNMENT_NOT_FOUND", "No assignment for order " + orderId));
        if (!riderId.equals(assignment.riderId())) {
            throw new DispatchException(Kind.FORBIDDEN, "NOT_YOUR_ORDER", "Order " + orderId + " is not assigned to rider " + riderId);
        }
        return assignment;
    }

    private void requireRider(UUID riderId) {
        if (repository.riderStatus(riderId).isEmpty()) {
            throw new DispatchException(Kind.NOT_FOUND, "RIDER_NOT_FOUND", "No rider " + riderId);
        }
    }

    private static DispatchException conflict(String code, String message) {
        return new DispatchException(Kind.CONFLICT, code, message);
    }

    private void publish(UUID orderId, Record event) {
        outbox.append(Topics.DISPATCH_EVENTS, orderId.toString(), event, orderId, null);
    }
}
