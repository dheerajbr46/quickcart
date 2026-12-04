# 08 — Claude Code Prompts (copy-paste, one per session/task)

How to use:
- Start each task in a fresh Claude Code session (or `/clear`) so context stays small. CLAUDE.md loads automatically.
- Use plan mode (Shift+Tab) for tasks marked **[plan]**: review the plan before letting it write code.
- After each task: run `./mvnw -q verify` yourself, skim the diff, commit, then write your interview note
  (template in `interview-notes/TEMPLATE.md`). Do not skip the skim — you must be able to explain every line.
- If Claude Code goes off-spec, reply: "Re-read docs/<file>. Your change violates <rule>. Fix only that."

---

## Phase 0

### 0.1 Skeleton [plan]
```
Read CLAUDE.md and docs/01-architecture.md. Create the Maven multi-module skeleton exactly as in the
"Repo layout" section: parent pom with dependencyManagement (Spring Boot BOM + Spring Cloud BOM +
Testcontainers BOM), modules libs/event-contracts, libs/messaging-support, the 6 services and 2 tools.
First check start.spring.io for the latest stable Spring Boot and matching Spring Cloud version and tell
me which you chose. Each service: application class, actuator, application.yml with its port and name,
one context-loads test. Add Maven wrapper. Do not add business code yet. Update docs/progress.md.
```

### 0.2 Local infra
```
Read docs/05-infrastructure.md. infra/docker-compose.yml already exists — review it, fix anything wrong,
add a healthcheck to every container. Create infra/postgres/init.sql creating order_db, inventory_db,
payment_db, dispatch_db with a user per DB. Create Makefile targets: up, down, logs, topics, psql-<db>,
reset (down -v). Create .env.example and make sure .gitignore covers .env and interview-notes/.
Verify with `make up` and `make topics`. Update progress.
```

### 0.3 Event contracts
```
Read docs/03-events.md and docs/services/libs.md. Implement libs/event-contracts: EventEnvelope, every
command/event record exactly as specified, GeoPoint, LineItem, Topics constants, EventTypes registry,
EnvelopeFactory. Jackson only, no Spring. Parameterized test: every registered type round-trips JSON,
and unknown fields are ignored on deserialization. Update progress.
```

### 0.4 Messaging support [plan]
```
Read docs/services/libs.md and docs/02-conventions.md (Messaging section). Implement libs/messaging-support
as a Spring Boot auto-configuration: Flyway-compatible SQL for outbox + processed_events shipped as
classpath:db/messaging/V0_1__messaging.sql (services include that location), OutboxWriter
(propagation MANDATORY), OutboxRelay (SKIP LOCKED, sequential sends, trace header capture/restore),
cleanup jobs, IdempotentHandler, Kafka producer/consumer defaults, DefaultErrorHandler + DLT, MDC.
Write the concurrency IT described in the doc with Testcontainers Postgres + Kafka. Explain to me the
exact failure window where duplicates can still happen and why that's acceptable. Update progress.
```

### 0.5 CI + README
```
Add .github/workflows/ci.yml per docs/05-infrastructure.md. Create README.md from README.template.md
(keep placeholders for numbers). Update progress.
```

## Phase 1

### 1.1 Inventory read side
```
Read docs/services/inventory-service.md. Implement schema (V1) and seed (V2: 3 Hyderabad stores —
Gachibowli, Madhapur, Kondapur — ~50 grocery products, FLASH-001 with on_hand 100 in each store),
and the read APIs: nearest store, products (paged, Redis cache 30s), prices. ProblemDetail errors.
ITs for nearest-store edge cases (outside all radii → 404). Update progress.
```

### 1.2 Reservations [plan]
```
Read docs/services/inventory-service.md "Reservation algorithm" carefully. Implement the consumers for
ReserveStock, ConfirmReservation, ReleaseStock, CommitStock using messaging-support (idempotent handler,
outbox replies) and the expiry job. Use JdbcTemplate with the exact conditional UPDATE. Implement ALL
tests listed under "Tests that must exist", especially the 200-concurrent-for-100 test and the
opposite-order deadlock test. Then explain to me, in plain words, why this beats optimistic locking on a
hot SKU and what isolation level we rely on. Update progress.
```

### 1.3 Order domain
```
Read docs/04-order-saga.md and docs/services/order-service.md. Implement ONLY the pure domain:
Order, OrderStatus, SagaInstance, SagaStep, and Order.apply(event) returning commands to send, including
every late-reply rule and compensation tracking. No Spring, no persistence. A parameterized unit test
that covers every row of the step table and every late-reply case. Update progress.
```

### 1.4 Order API
```
Implement order-service persistence (Flyway V1 per saga doc), InventoryClient (RestClient + Resilience4j),
PlaceOrderService with Idempotency-Key handling (request hash = SHA-256 of canonical JSON body), POST and
GET endpoints, ProblemDetail errors. For now take customerId from a header X-Customer-Id (JWT comes in
Phase 3 — leave a TODO). ITs for idempotency and NO_STORE_IN_RANGE. Update progress.
```

### 1.5 Saga orchestrator [plan]
```
Implement OrderSagaOrchestrator + reply listeners on inventory.events, payment.events, dispatch.events,
following docs/04-order-saga.md "Orchestrator rules" 1, 3, 4, 5 (timeouts come in Phase 2). One
transaction per reply. Emit OrderStatusChanged on every transition and record order_status_history.
IT: happy path with a test-only auto-replying participant → DELIVERED. IT: duplicate reply is ignored.
Update progress.
```

### 1.6 mock-psp
```
Read docs/services/tools.md (mock-psp). Implement authorizations/captures/voids/settlements with
idempotency, async signed webhooks (HMAC-SHA256, secret from env), token tok_decline. Chaos knobs can
default to 0 for now but wire the config. Small ITs. Update progress.
```

### 1.7 Payment [plan]
```
Read docs/services/payment-service.md. Implement schema, AuthorizePayment/CapturePayment/VoidPayment
consumers, PSP client (RestClient, idempotency keys), webhook endpoint with HMAC verification + dedupe,
state machine, ledger posting on capture with balanced-journal invariant. Resilience4j and AUTH_UNKNOWN
resolver come in Phase 2 — leave clear TODOs. Tests: journal balancing, commission rounding, duplicate
webhook, decline path (WireMock). Update progress.
```

### 1.8 Dispatch [plan]
```
Read docs/services/dispatch-service.md. Implement schema, Redis GEO index fed from rider.locations,
AssignRider consumer, matching with the conditional DB claim, offer polling, accept/decline/pickup/deliver
endpoints (riderId from header X-Rider-Id until Phase 3), outbox events, retry job for SEARCHING.
Offer-timeout and no-rider failure come in Phase 2. IT: two orders one rider concurrently → offered once.
Update progress.
```

### 1.9 Rider simulator
```
Read docs/services/tools.md (rider-simulator). Implement simulated riders without Keycloak for now
(use X-Rider-Id header) — random walk, location publishing to rider.locations, offer polling, accept,
move to store, pickup, move to drop-off, deliver. Speed multiplier config. Update progress.
```

### 1.10 E2E smoke
```
Create load-tests/smoke.sh (or a JBang/Java e2e module — your choice, justify it) that places one order
against locally running services and polls until DELIVERED or fails after 2 minutes, printing the status
timeline. Run it, fix any integration bugs, and list every bug you found and why it happened. Update progress.
```

## Phase 2

### 2.1–2.2 Timeouts & late replies [plan]
```
Implement SagaTimeoutScanner (SKIP LOCKED) and full CANCELLING → CANCELLED compensation tracking per
docs/04-order-saga.md. Configurable timeouts via SagaProperties. ITs: timeout at each step (use short
timeouts in test profile), two concurrent scanners time out each saga once, every late-reply case
produces the right compensation command. Update progress.
```

### 2.3–2.4 Payment resilience
```
Add Resilience4j (timeout, retry with backoff only on 5xx/timeouts, circuit breaker) to the PSP client,
AUTH_UNKNOWN status and the resolver job, and implement mock-psp chaos knobs + /admin/chaos. ITs from
the payment doc: 5xx-then-success same idempotency key, timeout → AUTH_UNKNOWN → resolved, void racing
authorize webhook. Update progress.
```

### 2.5 Dispatch failures
```
Implement offer expiry job, decline flow, search deadline → RiderAssignmentFailed, CancelAssignment →
AssignmentCancelled. All dispatch ITs from the doc. Update progress.
```

### 2.6–2.7 DLT + invariants
```
Propose (don't implement yet) how we should handle DLT messages: Kafka UI only vs. an admin endpoint vs.
a replay tool. Give trade-offs, then implement the option I choose and write an ADR. Then implement
the invariant checker from docs/06-testing-load-chaos.md. Update progress.
```

## Phase 3

### 3.1–3.2 Gateway & security [plan]
```
Read docs/services/gateway.md. Create the Keycloak realm export, gateway routes, JWT validation, Redis
rate limiter, correlation id filter, circuit breaker fallbacks. Make every service a resource server and
replace the X-Customer-Id / X-Rider-Id headers with JWT claims (remove the TODOs). Update rider-simulator
to log in via direct grant. Update the smoke test to get a token. Update progress.
```

### 3.3–3.4 Tracking
```
Read docs/services/tracking-service.md. Implement consumers, Redis state, SSE endpoint with snapshot +
heartbeat + throttling, Redis pub/sub fan-out, log notifier, and the static Leaflet page. IT with two
app instances. Update progress.
```

### 3.5 Reconciliation
```
Implement payment reconciliation per the payment doc (scheduled + manual endpoint, report persisted,
metric). IT with mock settlement data containing each discrepancy type. Update progress.
```

## Phase 4

### 4.1–4.2 Observability [plan]
```
Add the lgtm container usage, OTel agent download (Makefile target) and run configs. Verify a single
trace spans gateway → order → outbox relay → Kafka → inventory → Kafka → order; if the outbox breaks the
trace, fix trace propagation in messaging-support. Add custom metrics listed in docs and create
infra/grafana/quickcart.json dashboard. Tell me exactly what to screenshot for the README.
```

### 4.3 Images
```
Build images via Buildpacks for every service, add them to compose under profile "apps" with
application-docker.yml configs and the OTel agent. `make up-all` should bring up the whole system.
```

### 4.4 Load tests
```
Read docs/06-testing-load-chaos.md. Write load-tests/flash-sale.js and steady-state.js (k6, Keycloak
token in setup), a reset-seed script, and a post-run assertion for flash-sale. Run them with me, then
fill docs/results.md with real numbers and bottlenecks found. Suggest the top 3 tuning changes and the
expected effect before applying any.
```

### 4.5 Chaos
```
Create scripts for chaos scenarios C1–C6 with toxiproxy where needed. Run each, run the invariant
checker after, and document outcomes in docs/results.md. Fix any invariant violation found and add a
regression test for it.
```

## Phase 5
```
Create infra/helm/quickcart umbrella chart, kind config, Strimzi Kafka + KafkaTopic CRs, CloudNativePG
cluster, ingress, HPA for order-service. Script: make k8s-up. Then run steady-state against it with
3 order-service replicas and capture partition reassignment in Kafka UI/Grafana.
```

## Utility prompts
- **Review:** "Act as a senior reviewer. Review the diff of the last commit against CLAUDE.md rules and the service doc. List violations and risks, don't fix yet."
- **Interview drill:** "Ask me 5 hard interview questions about <component>, one at a time. Wait for my answer, then critique it." (Answers go in interview-notes/, never committed.)
- **Explain:** "Walk me through what happens, at the SQL and Kafka level, when two customers reserve the last unit at the same time."
