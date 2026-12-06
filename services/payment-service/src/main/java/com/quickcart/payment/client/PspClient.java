package com.quickcart.payment.client;

import java.net.http.HttpClient;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.quickcart.payment.config.PaymentProperties;
import com.quickcart.payment.domain.Payment;
import com.quickcart.payment.domain.PspOperation;
import com.quickcart.payment.domain.recon.Reconciliation;

import io.micrometer.observation.ObservationRegistry;

/**
 * mock-psp over HTTP. Every call carries an Idempotency-Key (paymentId:OPERATION), so repeating a
 * call after a timeout can never charge twice.
 * One method call is one HTTP attempt; retries and the circuit breaker are in {@link PspResilience}.
 */
@Component
public class PspClient {

    private final RestClient rest;

    PspClient(PaymentProperties properties, ObjectProvider<ObservationRegistry> observations) {
        // HTTP/1.1: the JDK client otherwise attempts an h2c upgrade on plain http, which some servers reset.
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.pspTimeout()).build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(http);
        requestFactory.setReadTimeout(properties.pspTimeout());
        this.rest = RestClient.builder()
                .baseUrl(properties.pspBaseUrl().toString())
                .requestFactory(requestFactory)
                .observationRegistry(observations.getIfAvailable(() -> ObservationRegistry.NOOP))
                .build();
    }

    public PspResponse authorize(Payment payment, String token) {
        return post("/v1/authorizations", payment.pspKey(PspOperation.AUTHORIZE),
                Map.of("amountMinor", payment.amountMinor(), "currency", payment.currency(), "token", token));
    }

    public PspResponse capture(Payment payment) {
        return post("/v1/captures", payment.pspKey(PspOperation.CAPTURE), Map.of("pspReference", payment.pspReference()));
    }

    public PspResponse voidAuthorization(Payment payment) {
        return post("/v1/voids", payment.pspKey(PspOperation.VOID), Map.of("pspReference", payment.pspReference()));
    }

    /** The code the PSP uses for "no such authorization", as opposed to any other 404. */
    public static final String AUTHORIZATION_NOT_FOUND = "AUTHORIZATION_NOT_FOUND";

    /** One attempt, no retry: the resolver that uses it runs again on its next pass anyway. */
    public PspLookup lookup(String idempotencyKey) {
        try {
            return rest.get().uri("/v1/authorizations/{key}", idempotencyKey).exchange((request, response) -> {
                int status = response.getStatusCode().value();
                if (status == 200) {
                    Body body = response.bodyTo(Body.class);
                    return body == null || body.status() == null ? new PspLookup.Unavailable("empty answer")
                            : new PspLookup.Found(body.status(), body.pspReference());
                }
                Body body = readQuietly(response);
                if (status == 404 && body != null && AUTHORIZATION_NOT_FOUND.equals(body.code())) {
                    return new PspLookup.NotFound();
                }
                return new PspLookup.Unavailable("HTTP " + status + (body == null ? "" : " " + body.code()));
            });
        } catch (ResourceAccessException e) {
            return new PspLookup.Unavailable(describe(e));
        }
    }

    /**
     * The PSP's settlement for one UTC day. One attempt: the caller (a nightly job or an operator) simply runs again.
     *
     * @throws SettlementUnavailableException if the PSP does not answer with the list
     */
    public List<Reconciliation.SettlementLine> settlements(LocalDate date) {
        try {
            return rest.get().uri("/v1/settlements?date={date}", date).exchange((request, response) -> {
                if (response.getStatusCode().value() != 200) {
                    throw new SettlementUnavailableException("PSP settlement for " + date + ": HTTP " + response.getStatusCode().value());
                }
                SettlementItem[] items = response.bodyTo(SettlementItem[].class);
                if (items == null) {
                    throw new SettlementUnavailableException("PSP settlement for " + date + ": empty body");
                }
                return Arrays.stream(items).map(i -> new Reconciliation.SettlementLine(i.pspReference(), i.amountMinor(),
                        i.currency(), i.capturedAt())).toList();
            });
        } catch (ResourceAccessException e) {
            throw new SettlementUnavailableException("PSP settlement for " + date + ": " + describe(e));
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record SettlementItem(String pspReference, long amountMinor, String currency, Instant capturedAt) {
    }

    private PspResponse post(String path, String idempotencyKey, Map<String, Object> body) {
        try {
            return rest.post().uri(path)
                    .header("Idempotency-Key", idempotencyKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .exchange((request, response) -> toResponse(response));
        } catch (ResourceAccessException e) {
            return new PspResponse.Unavailable(null, describe(e));
        }
    }

    /** "I/O error on POST …: null" hides a timeout; the root cause's type says what happened. */
    static String describe(ResourceAccessException e) {
        Throwable root = e.getMostSpecificCause();
        return root == e ? String.valueOf(e.getMessage())
                : root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
    }

    private static PspResponse toResponse(ConvertibleClientHttpResponse response) throws java.io.IOException {
        int status = response.getStatusCode().value();
        if (response.getStatusCode().is2xxSuccessful()) {
            Body body = response.bodyTo(Body.class);
            return new PspResponse.Accepted(status, body == null ? null : body.pspReference());
        }
        if (response.getStatusCode().is4xxClientError()) {
            Body body = readQuietly(response);
            return new PspResponse.Rejected(status, body == null ? null : body.code());
        }
        return new PspResponse.Unavailable(status, "HTTP " + status);
    }

    private static Body readQuietly(ConvertibleClientHttpResponse response) {
        try {
            return response.bodyTo(Body.class);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Body(String pspReference, String code, String status) {
    }
}
