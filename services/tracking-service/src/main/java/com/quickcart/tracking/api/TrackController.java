package com.quickcart.tracking.api;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.quickcart.tracking.config.TrackingProperties;
import com.quickcart.tracking.fanout.SseHub;
import com.quickcart.tracking.store.TrackStore;
import com.quickcart.tracking.store.TrackView;
import com.quickcart.web.security.Roles;

@RestController
class TrackController {

    private final TrackStore store;
    private final SseHub hub;
    private final TrackingProperties properties;

    TrackController(TrackStore store, SseHub hub, TrackingProperties properties) {
        this.store = store;
        this.hub = hub;
        this.properties = properties;
    }

    /**
     * Snapshot, then live updates. The stream is registered BEFORE the snapshot is read: an update published in
     * between is then both in the snapshot (Redis is written before publishing) and pushed, never in neither.
     * Clients apply updates by their timestamps, so the duplicate is harmless.
     */
    @GetMapping("/orders/{orderId}/track")
    SseEmitter track(@PathVariable UUID orderId, @AuthenticationPrincipal Jwt caller, Authentication auth)
            throws IOException {
        visible(orderId, caller, auth);
        SseEmitter emitter = hub.open(orderId, properties.streamTimeout().toMillis());
        TrackView view = visible(orderId, caller, auth);
        emitter.send(SseEmitter.event().name("snapshot").data(snapshot(view)));
        if (view.terminal()) {
            emitter.complete();
        }
        return emitter;
    }

    @GetMapping("/config.json")
    TrackingProperties.Page pageConfig() {
        return properties.page();
    }

    /** Unknown order or someone else's: the same 404, so order ids cannot be probed. */
    private TrackView visible(UUID orderId, Jwt caller, Authentication auth) {
        boolean ops = auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals(Roles.authority(Roles.OPS)));
        return store.find(orderId).filter(view -> view.customerId() != null)
                .filter(view -> ops || view.customerId().equals(caller.getSubject()))
                .orElseThrow(() -> new TrackingNotFound(orderId));
    }

    private static Map<String, Object> snapshot(TrackView v) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderId", v.orderId().toString());
        data.put("status", v.status());
        data.put("reason", v.reason());
        data.put("statusAt", v.statusAt() == null ? null : v.statusAt().toString());
        data.put("riderId", v.riderId() == null ? null : v.riderId().toString());
        data.put("etaSeconds", v.etaSeconds());
        data.put("assignedAt", v.assignedAt() == null ? null : v.assignedAt().toString());
        data.put("riderLat", v.riderLat());
        data.put("riderLng", v.riderLng());
        data.put("locationAt", v.locationAt() == null ? null : v.locationAt().toString());
        return data;
    }

    /** Written as problem+json whatever the Accept header (an EventSource asks for text/event-stream only). */
    @ExceptionHandler(TrackingNotFound.class)
    ResponseEntity<ProblemDetail> notFound(TrackingNotFound e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
        problem.setProperty("code", "TRACKING_NOT_FOUND");
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }

    static class TrackingNotFound extends RuntimeException {
        TrackingNotFound(UUID orderId) {
            super("No tracking for order " + orderId);
        }
    }
}
