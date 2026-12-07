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
  demo/chaos profiles raise them (Phase 4). Rates are validated (0..1). Each knob has a `MockPspIT` test
  (task 2.4): decline rate, error rate (500, not processed), timeout rate (slow, *still processed*), latency,
  duplicate webhooks, settlement drops.
- Unknown authorization/reference → 404 with code `AUTHORIZATION_NOT_FOUND` (payment-service only trusts that code).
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

### Implementation notes (task 1.9)
- Since 3.2: calls the gateway (`quickcart.sim.dispatch-base-url`, default `http://localhost:8080/api`). Rider N logs
  in to Keycloak as `riderN` (password grant, client `quickcart-loadtest`, secrets from `.env`), the token is cached
  until 60s before expiry, and a 401 drops it and retries once with a fresh login. `quickcart.sim.auth.enabled=false`
  sends no token. `RiderSimulatorIT`'s fake dispatch also plays Keycloak's token endpoint and checks each call's token
  belongs to the rider in the path; tests cover one login per rider and re-login after revocation (both mutation-checked).
- Riders 1..N use dispatch's seeded ids; home store = `stores[(N-1) % 3]`, same order as the dispatch seed. Max 30.
- `SimulatedRider` is a pure state machine (`STARTING → IDLE → DECIDING → TO_STORE → TO_CUSTOMER → IDLE`, plus
  `RETIRED`) driven by `tick(now, simulation)`; all I/O behind `DispatchApi` / `LocationSink`, so the lifecycle is
  unit-tested with a fake world and a hand-driven clock. A failed call keeps the state; the next tick retries.
  4xx means "rejected" (offer expired, order cancelled) → back to IDLE.
- One scheduler ticks every 500ms; each rider's tick runs on a virtual thread and skips if the previous one is still
  running, so one slow HTTP call delays one rider only.
- Pings go straight to Kafka (no outbox: no state behind a ping, the next one supersedes a lost one), key = riderId,
  every 2s, with `activeOrderId` while riding. Movement = straight line at 20 km/h × multiplier; idle riders wander
  inside 1 km of home at a quarter speed. Decision delay 1–5s real time (not scaled), accept rate 0.9.
- Admin: `GET /admin/riders`, `POST /admin/riders?count=` (extra riders finish their order, go offline, leave),
  `POST /admin/speed?multiplier=` (0 < m ≤ 10000).
- Gotcha found: declaring a `JsonMapper` @Bean replaced Boot's mapper and silently broke ProblemDetail output
  (`code` nested under `properties`). The wire mapper is a constant, not a bean.
- Restart mid-delivery (bug-log B45): `online` gets 409 while dispatch holds the rider. The rider then asks
  `GET /riders/{id}/assignment` and carries on with that order — to the store, or straight to the customer if it was
  already picked up. A rider holding only an OFFER gets 204 there and retries until the offer expires (≤ 30 s).
