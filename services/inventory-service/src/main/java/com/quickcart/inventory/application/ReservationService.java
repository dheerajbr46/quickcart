package com.quickcart.inventory.application;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.quickcart.contracts.CommitStock;
import com.quickcart.contracts.ConfirmReservation;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.LineItem;
import com.quickcart.contracts.ReleaseStock;
import com.quickcart.contracts.ReservationConfirmed;
import com.quickcart.contracts.ReservationExpired;
import com.quickcart.contracts.ReserveStock;
import com.quickcart.contracts.StockCommitted;
import com.quickcart.contracts.StockReleased;
import com.quickcart.contracts.StockReservationFailed;
import com.quickcart.contracts.StockReserved;
import com.quickcart.contracts.Topics;
import com.quickcart.inventory.domain.InvalidReservationException;
import com.quickcart.inventory.domain.OutOfStockException;
import com.quickcart.inventory.domain.ReservationLines;
import com.quickcart.inventory.domain.ReservationStatus;
import com.quickcart.inventory.domain.Store;
import com.quickcart.inventory.persistence.ReservationRepository;
import com.quickcart.inventory.persistence.ReservationRepository.Reservation;
import com.quickcart.messaging.Ids;
import com.quickcart.messaging.outbox.IdempotentHandler;
import com.quickcart.messaging.outbox.OutboxWriter;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Handles inventory commands. Each runs in one transaction with its dedupe row and its outbox
 * reply. Every command gets a reply, including no-ops, so the order saga can always advance.
 */
@Service
public class ReservationService {

    private static final Logger log = LoggerFactory.getLogger(ReservationService.class);

    private final ReservationRepository reservations;
    private final StoreDirectory stores;
    private final OutboxWriter outbox;
    private final IdempotentHandler idempotent;
    private final MeterRegistry meters;

    ReservationService(ReservationRepository reservations, StoreDirectory stores, OutboxWriter outbox,
            IdempotentHandler idempotent, MeterRegistry meters) {
        this.reservations = reservations;
        this.stores = stores;
        this.outbox = outbox;
        this.idempotent = idempotent;
        this.meters = meters;
    }

    public void reserve(EventEnvelope envelope, ReserveStock command) {
        try {
            idempotent.handle(envelope, () -> reserveInTransaction(envelope, command));
        } catch (OutOfStockException e) {
            // The first transaction rolled back every increment and its dedupe row. Record the
            // failure, and the fact that this event was handled, in a new one.
            idempotent.handle(envelope, () -> {
                List<String> unavailable = reservations.findUnavailable(command.storeId(), ReservationLines.normalize(command.items()));
                reply(envelope, command.orderId(), new StockReservationFailed(command.orderId(), "OUT_OF_STOCK",
                        unavailable.isEmpty() ? List.of(e.sku()) : unavailable));
            });
            count("out_of_stock");
        }
    }

    private void reserveInTransaction(EventEnvelope envelope, ReserveStock command) {
        UUID orderId = command.orderId();
        Optional<Reservation> existing = reservations.findByOrderId(orderId);
        if (existing.isPresent()) {
            reemit(envelope, existing.get());
            return;
        }
        List<LineItem> lines;
        try {
            lines = ReservationLines.normalize(command.items());
            if (command.holdSeconds() <= 0) {
                throw new InvalidReservationException("holdSeconds must be positive");
            }
        } catch (InvalidReservationException e) {
            reply(envelope, orderId, new StockReservationFailed(orderId, "INVALID_REQUEST", List.of()));
            count("invalid");
            return;
        }
        if (stores.find(command.storeId()).filter(Store::active).isEmpty()) {
            reply(envelope, orderId, new StockReservationFailed(orderId, "STORE_NOT_FOUND", List.of()));
            count("store_not_found");
            return;
        }
        for (LineItem line : lines) {     // sorted by SKU: consistent lock order
            if (!reservations.tryReserve(command.storeId(), line.sku(), line.quantity())) {
                throw new OutOfStockException(line.sku());
            }
        }
        UUID reservationId = Ids.newId();
        Instant expiresAt = reservations.insertHeld(reservationId, orderId, command.storeId(), command.holdSeconds(), lines);
        reply(envelope, orderId, new StockReserved(orderId, reservationId, expiresAt));
        count("reserved");
    }

    /** Same order, new message: answer with what already happened rather than reserving twice. */
    private void reemit(EventEnvelope envelope, Reservation reservation) {
        UUID orderId = reservation.orderId();
        if (reservation.status().holdsStock() || reservation.status() == ReservationStatus.COMMITTED) {
            reply(envelope, orderId, new StockReserved(orderId, reservation.id(), reservation.expiresAt()));
        } else {
            reply(envelope, orderId, new StockReservationFailed(orderId, "RESERVATION_" + reservation.status(), List.of()));
        }
    }

    /**
     * A HELD reservation past its expiry but not yet swept is still confirmed: its stock was never
     * released, so honouring it is safe. Once the expiry job has run, the answer is ReservationExpired.
     */
    public void confirm(EventEnvelope envelope, ConfirmReservation command) {
        idempotent.handle(envelope, () -> {
            UUID orderId = command.orderId();
            boolean confirmed = reservations.transition(orderId, List.of(ReservationStatus.HELD), ReservationStatus.CONFIRMED)
                    .isPresent();
            ReservationStatus status = confirmed ? ReservationStatus.CONFIRMED
                    : reservations.findByOrderId(orderId).map(Reservation::status).orElse(null);
            if (status == ReservationStatus.CONFIRMED || status == ReservationStatus.COMMITTED) {
                reply(envelope, orderId, new ReservationConfirmed(orderId));
            } else {
                reply(envelope, orderId, new ReservationExpired(orderId));
            }
        });
    }

    public void release(EventEnvelope envelope, ReleaseStock command) {
        idempotent.handle(envelope, () -> {
            UUID orderId = command.orderId();
            reservations.transition(orderId, List.of(ReservationStatus.HELD, ReservationStatus.CONFIRMED), ReservationStatus.RELEASED)
                    .ifPresent(released -> reservations.releaseStock(released.storeId(), reservations.lines(released.id())));
            reply(envelope, orderId, new StockReleased(orderId, command.reason()));
        });
    }

    public void commit(EventEnvelope envelope, CommitStock command) {
        idempotent.handle(envelope, () -> {
            UUID orderId = command.orderId();
            Optional<Reservation> committed = reservations.transition(orderId, List.of(ReservationStatus.CONFIRMED),
                    ReservationStatus.COMMITTED);
            if (committed.isPresent()) {
                reservations.commitStock(committed.get().storeId(), reservations.lines(committed.get().id()));
            } else {
                ReservationStatus status = reservations.findByOrderId(orderId).map(Reservation::status).orElse(null);
                if (status != ReservationStatus.COMMITTED) {
                    // The saga only commits a confirmed order; reaching here means an invariant broke.
                    log.error("CommitStock for order {} with reservation in state {}", orderId, status);
                    meters.counter("quickcart.inventory.commit_without_reservation").increment();
                }
            }
            reply(envelope, orderId, new StockCommitted(orderId));
        });
    }

    /** Releases one batch of expired holds; returns how many. */
    public List<UUID> expireBatch(int limit) {
        List<Reservation> expired = reservations.lockExpired(limit);
        for (Reservation reservation : expired) {
            reservations.releaseStock(reservation.storeId(), reservations.lines(reservation.id()));
            reservations.setStatus(reservation.id(), ReservationStatus.EXPIRED);
            outbox.append(Topics.INVENTORY_EVENTS, reservation.orderId().toString(),
                    new ReservationExpired(reservation.orderId()), reservation.orderId(), null);
        }
        if (!expired.isEmpty()) {
            meters.counter("quickcart.inventory.reservations", "outcome", "expired").increment(expired.size());
        }
        return expired.stream().map(Reservation::orderId).toList();
    }

    private void reply(EventEnvelope cause, UUID orderId, Record payload) {
        outbox.append(Topics.INVENTORY_EVENTS, orderId.toString(), payload, cause.correlationId(), cause.eventId());
    }

    private void count(String outcome) {
        meters.counter("quickcart.inventory.reservations", "outcome", outcome).increment();
    }
}
