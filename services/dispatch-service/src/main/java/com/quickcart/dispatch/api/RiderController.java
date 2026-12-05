package com.quickcart.dispatch.api;

import java.time.Instant;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.dispatch.application.DispatchService;
import com.quickcart.dispatch.domain.Assignment;
import com.quickcart.dispatch.domain.DispatchException;
import com.quickcart.dispatch.persistence.DispatchRepository;

/** Rider app API. TODO(phase 3): riderId from the JWT (role rider); until then the X-Rider-Id header. */
@RestController
@RequestMapping("/riders/{riderId}")
class RiderController {

    static final String RIDER_HEADER = "X-Rider-Id";

    private final DispatchService dispatch;
    private final DispatchRepository repository;

    RiderController(DispatchService dispatch, DispatchRepository repository) {
        this.dispatch = dispatch;
        this.repository = repository;
    }

    @PostMapping("/online")
    ResponseEntity<Void> online(@PathVariable UUID riderId, @RequestHeader(RIDER_HEADER) UUID caller) {
        dispatch.goOnline(self(riderId, caller));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/offline")
    ResponseEntity<Void> offline(@PathVariable UUID riderId, @RequestHeader(RIDER_HEADER) UUID caller) {
        dispatch.goOffline(self(riderId, caller));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/offer")
    ResponseEntity<AssignmentView> offer(@PathVariable UUID riderId, @RequestHeader(RIDER_HEADER) UUID caller) {
        return repository.findOffer(self(riderId, caller)).map(AssignmentView::of).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/offers/{orderId}/accept")
    AssignmentView accept(@PathVariable UUID riderId, @PathVariable UUID orderId, @RequestHeader(RIDER_HEADER) UUID caller) {
        return AssignmentView.of(dispatch.accept(self(riderId, caller), orderId));
    }

    @PostMapping("/offers/{orderId}/decline")
    ResponseEntity<Void> decline(@PathVariable UUID riderId, @PathVariable UUID orderId, @RequestHeader(RIDER_HEADER) UUID caller) {
        dispatch.decline(self(riderId, caller), orderId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/orders/{orderId}/pickup")
    ResponseEntity<Void> pickup(@PathVariable UUID riderId, @PathVariable UUID orderId, @RequestHeader(RIDER_HEADER) UUID caller) {
        dispatch.pickup(self(riderId, caller), orderId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/orders/{orderId}/deliver")
    ResponseEntity<Void> deliver(@PathVariable UUID riderId, @PathVariable UUID orderId, @RequestHeader(RIDER_HEADER) UUID caller) {
        dispatch.deliver(self(riderId, caller), orderId);
        return ResponseEntity.noContent().build();
    }

    private static UUID self(UUID riderId, UUID caller) {
        if (!riderId.equals(caller)) {
            throw new DispatchException(DispatchException.Kind.FORBIDDEN, "NOT_YOUR_RIDER", "Riders can only act for themselves");
        }
        return riderId;
    }

    record AssignmentView(UUID orderId, UUID storeId, GeoPoint pickup, GeoPoint dropoff, String status, Instant offerExpiresAt) {
        static AssignmentView of(Assignment a) {
            return new AssignmentView(a.orderId(), a.storeId(), a.pickup(), a.dropoff(), a.status().name(), a.offerExpiresAt());
        }
    }
}
