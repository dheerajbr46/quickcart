# Progress

Claude Code: update this file at the end of every task (check the box, add a one-line note + date).

## Phase 0 — Foundation
- [x] 0.1 Maven parent + module skeletons — 2026-12-04: 10 modules, Boot 4.2.0, Cloud 2026.0.0; 8 context tests pass.
- [x] 0.2 docker-compose, Postgres init, Makefile, env, gitignore — 2026-12-04: pinned images, healthchecks, per-service DB isolation, `make psql-<db>`, added rider.locations.DLT.
- [x] 0.3 event-contracts — 2026-12-04: 26 message types, registry, topics, envelope factory; 62 tests.
- [x] 0.4 messaging-support (outbox, relay, idempotent consumer) — 2026-12-04: key-bucket relay (ADR-0007), idempotent handler, Kafka defaults + DLT, MDC, trace propagation; 20 unit + 14 integration tests.
- [x] 0.5 CI + README skeleton — 2026-12-04: GitHub Actions (JDK 21, Maven cache, verify, test reports); README with placeholder badge owner.

## Phase 1 — Happy path
- [x] 1.1 inventory: schema, seed, read APIs — 2026-12-04: 3 stores, 51 SKUs (FLASH-001 = 100 each), nearest/products/prices/restock, Redis catalog cache with Postgres fallback.
- [x] 1.2 inventory: reservation commands + expiry + concurrency ITs — 2026-12-04: conditional UPDATE, SKU lock order, expiry job, all spec ITs + Kafka round trip; mutants (read-check-write, unsorted) caught.
- [x] 1.3 order: domain state machine — 2026-12-04: pure Order.apply/onTimeout → Transition; 47 unit tests (full table, late replies, absorbing terminals); 4 mutants caught. Saga doc clarified: ReservationExpired in RIDER_ASSIGNED cancels; stale replies never throw.
- [x] 1.4 order: API + idempotency + inventory client — 2026-12-04: per-customer idempotency (ADR-0008), Resilience4j retry+breaker, 14 ITs over a real HTTP fake; E2E smoke against real inventory found the offset-reset bug.
- [x] 1.5 order: saga orchestrator — 2026-12-04: orchestrator + reply listener; ITs: happy path → DELIVERED, decline → CANCELLED, duplicate, re-emit, late auth, racing compensation acks (mutant caught).
- [x] 1.6 mock-psp — 2026-12-04: in-memory PSP, idempotent auth/capture/void/settlements, signed retried webhooks, chaos wired (defaults 0); 12 tests.
- [x] 1.7 payment: authorize/capture/void + ledger — 2026-12-04: commands + PSP client + HMAC webhooks + CAS state machine + ledger (DB-enforced balance, append-only); 27 tests (WireMock) + smoke vs real mock-psp.
- [x] 1.8 dispatch: matching + rider APIs — 2026-12-04: Redis GEO index + DB claim, offers, accept/decline/pickup/deliver, cancel, retry job; 12 tests; double-booking mutant caught by claim and by a partial unique index.
- [x] 1.9 rider-simulator — 2026-12-04: pure rider state machine (9 unit tests) + fleet on virtual threads, Kafka pings keyed by riderId, admin count/speed; IT with Kafka + fake dispatch.
- [x] 1.10 e2e smoke — 2026-12-04: `make apps` + `make smoke` (bash + curl + jq); happy path DELIVERED in 23s, decline path CANCELLED in 1s; cross-service state verified. Phase 1 done.

## Phase 2 — Failure handling
- [x] 2.1 timeouts + compensation tracking — 2026-12-05: SagaTimeoutScanner, per-saga tx locking the orders row first (ADR-0009); concurrent scanners time out each saga once (mutation-verified).
- [x] 2.2 late replies — 2026-12-05: `SagaTimeoutIT` drives every late-reply rule after real timeouts and checks the compensation commands in the outbox.
- [x] 2.3 payment resilience + AUTH_UNKNOWN — 2026-12-05: Retry wraps CircuitBreaker on single PSP attempts, `PaymentResolver` for every non-terminal status (ADR-0010); `PaymentResilienceIT` 12 tests, 5 mutants killed.
- [x] 2.4 mock-psp chaos knobs — 2026-12-05: knobs existed since 1.6; added tests for decline rate, latency, settlement drops; 404 code `AUTHORIZATION_NOT_FOUND`.
- [x] 2.5 dispatch failures — 2026-12-05: `OfferExpiryJob`, search deadline → FAILED + `RiderAssignmentFailed`, per-assignment SKIP LOCKED transactions in both jobs; `DispatchFailuresIT` (real jobs, short timings) + 4 DispatchIT tests; mutation-checked.
- [x] 2.6 DLT handling — 2026-12-05: admin endpoint chosen (ADR-0011): `/admin/dlt` list/replay/discard/replay-pending in every consuming service via messaging-support, audit table, `quickcart.dlt.*` metrics; `DeadLetterAdminIT` 7 tests, 3 mutants killed; poison-message demo on the real stack.
- [x] 2.7 invariant checker — 2026-12-05: `load-tests/check-invariants.sh` (+ `--selftest`), snapshot into a scratch DB, per-DB local checks; `make check-invariants` / `test-invariants`. First run found B27 (test data).

## Phase 3 — Edge & real-time
- [x] 3.1 gateway — 2026-12-05: routes, JWT, Redis rate limit on POST /api/orders, correlation id, breaker + time limiter with ProblemDetail fallbacks; `GatewayIT` 15 tests, 4 mutants killed.
- [x] 3.2 Keycloak + resource servers — 2026-12-05: realm import (ids = domain ids, audience mapper, secrets via placeholders), `libs/web-support` (ADR-0012), all services on JWT, simulator logs in, smoke via gateway; live checks: 401/403/404/429 as designed. Bug B28.
- [x] 3.3 tracking-service — 2026-12-05: Redis state with Lua CAS, pub/sub fan-out, SSE snapshot/heartbeat/throttle, log notifier once per status (ADR-0013); `TrackingIT` 7 + `TwoInstancesIT`; 5 mutants killed. Found B29 (listener id = group).
- [x] 3.4 tracking page — 2026-12-05: PKCE login, demo order, Leaflet map with moving rider, timeline, ETA; verified in a real browser (found B30, CORS preflight). Screenshot `docs/images/tracking-live.png`.
- [x] 3.5 reconciliation — 2026-12-05: nightly + `POST /admin/reconciliation`, four outcomes with midnight tolerance, stored report, gauge (ADR-0014); `ReconciliationTest` 7, `ReconciliationIT` 4, 5 mutants killed; live run matched a fresh order.

## Phase 4 — Prove it
- [x] 4.1 tracing — 2026-12-05: OTel agent 2.34.0 via `make otel-agent` + run-apps; one trace across 7 services through the outbox (`docs/images/trace-order.png`); logs in Loki with trace ids.
- [x] 4.2 metrics + dashboard — 2026-12-05: Micrometer OTLP export (needs `spring-boot-opentelemetry` in Boot 4), histograms, `saga.time_to_confirmed`; `infra/grafana/quickcart.json` 29 panels, all queries checked live (`docs/images/dashboard.png`). Found B32, B33.
- [x] 4.3 images + apps profile — 2026-12-05: Buildpacks images + health-checker buildpack, `make images` / `make up-all` / `make down-all`, issuer vs in-network JWKS via `KC_HOSTNAME`; 14 containers healthy, smoke both paths. Found B34, B35.
- [ ] 4.4 load tests + results.md — IN PROGRESS (2026-12-05). Done: `load-tests/flash-sale.{js,sh}` (retrying buyers,
  DB verdict), `steady-state.{js,sh}`, 1,000 realm shoppers. Found and fixed B36–B40. Measured (M1 Pro, Docker VM
  8 CPU / 7.75 GiB, full tracing): zero oversell in every run (units taken = accepted orders, ≤100); latency SLO not
  met above ~10–20 orders/s — order→inventory breaker flaps under CPU contention (500ms budget, retries counted,
  20-call window ≈ 1s of traffic) and the VM swaps. TODO: `docs/results.md` with these numbers + screenshots;
  consider time-based breaker window; more Docker memory (≥12 GB) for 2,000-buyer runs.
- [ ] 4.5 chaos C1–C6

## Phase 5 — Kubernetes (optional)
- [ ] 5.1 Helm + kind
- [ ] 5.2 Strimzi + CNPG
- [ ] 5.3 HPA demo
- [ ] 5.4 README + LinkedIn

## Notes / decisions log
Every bug, spec error and process failure found so far, with root cause, fix and regression guard: `docs/bug-log.md`.

- 2026-12-04: Spring Boot 4.2.0 + Spring Cloud 2026.0.0, Testcontainers 2.0.5, Java 21. Boot 4 uses Jackson 3 (`tools.jackson`).
- 2026-12-04: added `currency` to PaymentAuthorized/PaymentCaptured so every amount carries its ISO currency (CLAUDE.md money rule).
- 2026-12-04: outbox relay uses key buckets + advisory locks instead of row locks; rows ordered by `seq` (ADR-0007).
- 2026-12-04: services must include `classpath:db/messaging` in `spring.flyway.locations`.
- 2026-12-04: local Postgres is published on host port 5442 (5432/5433 taken by local installs).
- 2026-12-04: consumers default to `auto.offset.reset=earliest`. The 1.4 end-to-end smoke test showed a new
  `inventory-service` group skipping a ReserveStock published just before it was assigned partitions (Kafka's
  default is `latest`). The lib's ITs had masked it by setting `earliest` in their own config; now they test the default.
- 2026-12-04: idempotency keys are unique per customer, not globally (ADR-0008).
- 2026-12-04 (1.10): smoke is a bash script (curl + jq), not a Java module. It treats the system as a black box,
  as a client would, needs no build, and CI can run it as-is; assertions on internals belong in the ITs.
  `infra/run-apps.sh` runs the six apps as JVMs (logs/pids in `.run/`). Findings:
  - No QuickCart bugs on this run. Beyond the order status, it checked every service's state: reservation
    COMMITTED/RELEASED, `reserved` back to 0, payment CAPTURED/AUTH_FAILED, a balanced 4-line journal
    (10300 = 7020 + 780 + 2500), assignment DELIVERED with the rider AVAILABLE, no unpublished outbox rows,
    no ERROR lines.
  - Two early runs "hung" at RIDER_ASSIGNED / PICKED_UP: the Mac entered maintenance sleep for ~15 min mid-run
    (`pmset` log; Hikari "clock leap"; Docker VM clock frozen, so DB timestamps lagged host time). The script now
    sets curl timeouts, reports durations from server history, and `EXPECT=` asserts either terminal state.
    Run under `caffeinate -s` on a laptop.
  - Earlier end-to-end runs (1.4–1.7) found the bugs fixed then: consumers starting at `latest`, the
    `${PSP_WEBHOOK_SECRET}` placeholder binding literally, and the JDK client's h2c upgrade reset by the server.
  - 1.9 found a `JsonMapper` @Bean replacing Boot's mapper and breaking ProblemDetail output.
  - MockPspIT failed once in a full build (HTML instead of JSON); the cause is not proven (bug-log B21). The test
    now calls 127.0.0.1 and, on a non-JSON response, fails with status, Content-Type, Server and body.
- 2026-12-05: bug audit. Added regression guards that were missing: `WebhookSecretRequiredTest` in mock-psp and
  payment-service (mutation-verified) and `make check-isolation` (16 user × database pairs, negative control verified).
