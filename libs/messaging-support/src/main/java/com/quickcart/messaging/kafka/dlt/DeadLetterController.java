package com.quickcart.messaging.kafka.dlt;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.messaging.kafka.dlt.DeadLetterEntry.Status;

/**
 * Operator endpoints for dead letters (ADR-0011). Every service that consumes Kafka gets these from
 * messaging-support. Role ops/admin: web-support's shared rule for {@code /admin/**} (ADR-0012); the gateway does
 * not route /admin, so operators reach a service directly.
 */
@RestController
@RequestMapping("/admin/dlt")
public class DeadLetterController {

    private final DeadLetterAdmin admin;

    DeadLetterController(DeadLetterAdmin admin) {
        this.admin = admin;
    }

    @GetMapping
    Map<String, Object> list(@RequestParam Optional<Status> status) {
        return Map.of("topics", admin.deadLetterTopics(), "entries", admin.list(status));
    }

    @PostMapping("/{topic}/{partition}/{offset}/replay")
    DeadLetterEntry replay(@PathVariable String topic, @PathVariable int partition, @PathVariable long offset) {
        return admin.replay(topic, partition, offset);
    }

    @PostMapping("/{topic}/{partition}/{offset}/discard")
    DeadLetterEntry discard(@PathVariable String topic, @PathVariable int partition, @PathVariable long offset,
            @RequestBody(required = false) DiscardRequest request) {
        return admin.discard(topic, partition, offset, request == null ? null : request.reason());
    }

    @PostMapping("/{topic}/replay-pending")
    Map<String, Object> replayPending(@PathVariable String topic) {
        List<DeadLetterEntry> replayed = admin.replayPending(topic);
        return Map.of("replayed", replayed.size(), "entries", replayed);
    }

    /** Answered here, not by the service's own advice, so every service gets the same problem codes. */
    @ExceptionHandler(DeadLetterException.class)
    ResponseEntity<ProblemDetail> problem(DeadLetterException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(e.status()), e.getMessage());
        problem.setType(URI.create("https://quickcart.dev/problems/" + e.code().toLowerCase().replace('_', '-')));
        problem.setProperty("code", e.code());
        return ResponseEntity.status(e.status()).body(problem);
    }

    record DiscardRequest(String reason) {
    }
}
