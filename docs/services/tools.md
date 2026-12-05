# Tools: mock-psp (:8090) and rider-simulator (:8091)

## mock-psp — fake payment gateway with failure injection
Small Spring Boot app, in-memory store (ConcurrentHashMap) + optional H2. Not "production" code, but clean.

| Method | Path | Behavior |
|---|---|---|
| POST | `/v1/authorizations` | header `Idempotency-Key`; body `{amountMinor, currency, token}` → `202 {pspReference, status: PENDING}`; same key → same response |
| GET | `/v1/authorizations/{idempotencyKey}` | current status or 404 |
| POST | `/v1/captures` `{pspReference}` / `/v1/voids` `{pspReference}` | 202 then webhook |
| GET | `/v1/settlements?date=` | captured items for that date |
| POST | `/admin/chaos` | change failure settings at runtime |

After a delay it POSTs a webhook to `payment-service /webhooks/psp`:
`{pspEventId, type: AUTHORIZATION_SUCCEEDED|AUTHORIZATION_DECLINED|CAPTURE_SUCCEEDED|VOID_SUCCEEDED, pspReference, idempotencyKey, amountMinor}`
signed with header `X-PSP-Signature: hex(HMAC_SHA256(secret, body))`.

Chaos settings (config + runtime): `declineRate` (default 0.05; token `tok_decline` always declines),
`errorRate` (5xx), `timeoutRate` (sleep past client timeout but still process!), `latencyMs` range,
`duplicateWebhookRate` (send webhook twice), `webhookDelayMs`, `dropSettlementRate` (for recon demo).

### Implementation notes (task 1.6)
- Chaos knobs are wired (config `quickcart.psp.chaos.*` + `GET/POST /admin/chaos`) but all default to 0;
  demo/chaos profiles raise them (Phase 4). Rates are validated (0..1).
- `errorRate` fails **before** processing (a retry is the only copy); `timeoutRate` sleeps **after** processing
  (the client times out though the PSP did the work → AUTH_UNKNOWN in payment-service).
- Same `Idempotency-Key` + same body → same `pspReference`; same key + different body → 422.
- A void can overtake a pending authorization: the authorization webhook is then suppressed and only
  `VOID_SUCCEEDED` is sent. Capture/void of the wrong state → 409; repeated capture/void → 202, no new webhook.
- Webhooks: delivered after `webhookDelayMs`, retried 3× with exponential backoff on non-2xx (at-least-once);
  `duplicateWebhookRate` re-sends the same `pspEventId`. Settlement drops are deterministic per reference.
- The HMAC signer is deliberately not shared with payment-service: the PSP is an external party, and a shared
  class would hide a mismatch between what it signs and what we verify.
- No default for `PSP_WEBHOOK_SECRET`: startup fails without it.

## rider-simulator
Spring Boot app with N simulated riders (config, default 20) placed randomly around the seeded stores.
Each rider is a state machine on a scheduler:
- Logs in via Keycloak (direct grant) as `riderN`, goes online.
- IDLE: random walk near home store, publish `RiderLocationUpdated` to `rider.locations` every 2s (directly to Kafka).
- Polls `/api/riders/{id}/offer`; accepts with probability `acceptRate` (default 0.9) after 1–5s.
- ASSIGNED: moves toward store at configured speed (simulation speed multiplier, default 10x), calls pickup,
  moves toward drop-off, calls deliver.
- `POST /admin/riders?count=` and `/admin/speed?multiplier=` to control demos.
