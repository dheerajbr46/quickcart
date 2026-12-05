package com.quickcart.mockpsp.api;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.mockpsp.chaos.Chaos;
import com.quickcart.mockpsp.config.PspProperties;
import com.quickcart.mockpsp.domain.PspAuthorization;
import com.quickcart.mockpsp.webhook.WebhookEvent;
import com.quickcart.mockpsp.webhook.WebhookSender;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * The fake gateway. Everything answers 202 and the real outcome arrives by webhook, like a real
 * PSP. A chaos "timeout" sleeps past the client's timeout but still processes the request: the
 * client then does not know the outcome, which is exactly the AUTH_UNKNOWN case payment-service must handle.
 */
@RestController
class PspController {

    static final String DECLINE_TOKEN = "tok_decline";

    private final Map<String, PspAuthorization> byKey = new ConcurrentHashMap<>();
    private final Map<String, PspAuthorization> byReference = new ConcurrentHashMap<>();
    private final Chaos chaos;
    private final WebhookSender webhooks;
    private final PspProperties properties;
    private final Clock clock;

    PspController(Chaos chaos, WebhookSender webhooks, PspProperties properties, Clock clock) {
        this.chaos = chaos;
        this.webhooks = webhooks;
        this.properties = properties;
        this.clock = clock;
    }

    @PostMapping("/v1/authorizations")
    ResponseEntity<AuthorizationResponse> authorize(@RequestHeader("Idempotency-Key") @NotBlank @Size(max = 128) String key,
            @Valid @RequestBody AuthorizationRequest request) throws InterruptedException {
        injectFailures();
        PspAuthorization authorization = byKey.computeIfAbsent(key, k -> create(k, request));
        if (!authorization.sameRequest(request.amountMinor(), request.currency(), request.token())) {
            throw new IdempotencyKeyReusedException();
        }
        afterProcessing();
        return ResponseEntity.accepted().body(new AuthorizationResponse(authorization.pspReference(), "PENDING"));
    }

    @GetMapping("/v1/authorizations/{key}")
    AuthorizationStatus status(@PathVariable String key) {
        PspAuthorization authorization = byKey.get(key);
        if (authorization == null) {
            throw new NotFoundException("No authorization with idempotency key " + key);
        }
        return new AuthorizationStatus(authorization.pspReference(), authorization.idempotencyKey(),
                authorization.status().name(), authorization.amountMinor(), authorization.currency());
    }

    @PostMapping("/v1/captures")
    ResponseEntity<Map<String, String>> capture(@Valid @RequestBody ReferenceRequest request) throws InterruptedException {
        injectFailures();
        PspAuthorization authorization = find(request.pspReference());
        if (authorization.capture(clock.instant())) {
            webhooks.send(event(WebhookEvent.CAPTURE_SUCCEEDED, authorization), () -> true);
        }
        afterProcessing();
        return ResponseEntity.accepted().body(Map.of("pspReference", authorization.pspReference(), "status", "PENDING"));
    }

    @PostMapping("/v1/voids")
    ResponseEntity<Map<String, String>> voidAuthorization(@Valid @RequestBody ReferenceRequest request) throws InterruptedException {
        injectFailures();
        PspAuthorization authorization = find(request.pspReference());
        if (authorization.voidIt()) {
            webhooks.send(event(WebhookEvent.VOID_SUCCEEDED, authorization), () -> true);
        }
        afterProcessing();
        return ResponseEntity.accepted().body(Map.of("pspReference", authorization.pspReference(), "status", "PENDING"));
    }

    /** Captured items for a UTC date; dropSettlementRate leaves some out (for the reconciliation demo). */
    @GetMapping("/v1/settlements")
    List<SettlementItem> settlements(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return byReference.values().stream()
                .filter(a -> a.capturedAt() != null && a.capturedAt().atZone(ZoneOffset.UTC).toLocalDate().equals(date))
                .filter(a -> !chaos.dropFromSettlement(a.pspReference()))
                .sorted(Comparator.comparing(PspAuthorization::capturedAt))
                .map(a -> new SettlementItem(a.pspReference(), a.idempotencyKey(), a.amountMinor(), a.currency(), a.capturedAt()))
                .toList();
    }

    private PspAuthorization create(String key, AuthorizationRequest request) {
        boolean decline = DECLINE_TOKEN.equals(request.token()) || chaos.decline();
        PspAuthorization authorization = new PspAuthorization("psp_" + UUID.randomUUID(), key, request.amountMinor(),
                request.currency(), request.token(), decline);
        byReference.put(authorization.pspReference(), authorization);
        // Decided now, announced later. If a void overtakes it, resolve() returns false and nothing is sent.
        webhooks.send(event(decline ? WebhookEvent.AUTHORIZATION_DECLINED : WebhookEvent.AUTHORIZATION_SUCCEEDED,
                authorization), authorization::resolve);
        return authorization;
    }

    private PspAuthorization find(String reference) {
        PspAuthorization authorization = byReference.get(reference);
        if (authorization == null) {
            throw new NotFoundException("No authorization " + reference);
        }
        return authorization;
    }

    private WebhookEvent event(String type, PspAuthorization authorization) {
        return new WebhookEvent("evt_" + UUID.randomUUID(), type, authorization.pspReference(),
                authorization.idempotencyKey(), authorization.amountMinor(), authorization.currency());
    }

    /** Before processing: a 5xx means the request was NOT processed, so a retry is the only copy. */
    private void injectFailures() throws InterruptedException {
        long latency = chaos.latencyMs();
        if (latency > 0) {
            Thread.sleep(latency);
        }
        if (chaos.error()) {
            throw new InjectedFailureException();
        }
    }

    /** After processing: the client times out although the PSP did the work. */
    private void afterProcessing() throws InterruptedException {
        if (chaos.timeout()) {
            Thread.sleep(properties.timeoutSleep());
        }
    }

    record AuthorizationRequest(@Positive long amountMinor, @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency,
            @NotBlank @Size(max = 128) String token) {
    }

    record AuthorizationResponse(String pspReference, String status) {
    }

    record AuthorizationStatus(String pspReference, String idempotencyKey, String status, long amountMinor, String currency) {
    }

    record ReferenceRequest(@NotBlank String pspReference) {
    }

    record SettlementItem(String pspReference, String idempotencyKey, long amountMinor, String currency, Instant capturedAt) {
    }

    static class NotFoundException extends RuntimeException {
        NotFoundException(String message) {
            super(message);
        }
    }

    static class IdempotencyKeyReusedException extends RuntimeException {
        IdempotencyKeyReusedException() {
            super("Idempotency-Key reused with a different request");
        }
    }

    static class InjectedFailureException extends RuntimeException {
        InjectedFailureException() {
            super("Injected failure (chaos errorRate)");
        }
    }
}
