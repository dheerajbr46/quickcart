# QuickCart — Diagrams (architecture, HLD, sequences, LLD)

All diagrams are Mermaid (GitHub renders them) and are drawn from the code as of 2026-12-06: class, table, topic and
Redis key names are the real ones. Narrative and rationale live in `01-architecture.md`, `03-events.md`,
`04-order-saga.md` and the ADRs; this file is the picture book.

Contents
1. [End-to-end architecture](#1-end-to-end-architecture) (runtime view: every process, port, store and link)
2. [High-level design](#2-high-level-design) (logical layers, ownership, sync vs async, cross-cutting)
3. [Sequence diagrams](#3-sequence-diagrams) — happy path, outbox → Kafka → idempotent consumer, flash-sale
   reservation, payment declined, PSP timeout + resolver, rider timeout racing a pickup (pivot), live tracking,
   reconciliation
4. [Low-level design](#4-low-level-design) — state machines, class diagrams per service, data model (ER) per database,
   Kafka topic map, Redis keys

---

## 1. End-to-end architecture

```mermaid
flowchart TB
  subgraph Clients
    WEB["Customer app / tracking page<br/>(browser, PKCE login)"]
    K6["k6 load tests"]
    SIM["rider-simulator :8091<br/>simulated riders"]
  end

  subgraph Edge
    GW["gateway :8080 — Spring Cloud Gateway<br/>JWT · rate limit · circuit breakers · bulkhead"]
    KC["Keycloak :8180<br/>identity (OIDC)"]
  end

  subgraph Services["Spring Boot services (Java 21) — each owns one database and validates the JWT"]
    OS["order-service :8081<br/>orders + saga orchestrator<br/>order_db"]
    IS["inventory-service :8082<br/>stores · catalog · stock<br/>inventory_db"]
    PS["payment-service :8083<br/>payments · ledger · recon<br/>payment_db"]
    DS["dispatch-service :8084<br/>riders · assignments<br/>dispatch_db"]
    TS["tracking-service :8085<br/>SSE live view<br/>Redis only"]
  end

  subgraph Infra["Infrastructure"]
    KAFKA[["Kafka :9092 (KRaft)<br/>commands · events · rider.locations · DLT<br/>key = orderId"]]
    PG[("Postgres 16<br/>4 databases, 4 users")]
    RD[("Redis 7<br/>rate limits · caches · rider GEO<br/>track views · pub/sub")]
  end

  subgraph External["External / tooling"]
    PSP["mock-psp :8090<br/>payment gateway"]
    OBS["otel-lgtm :3000<br/>Grafana · Tempo · Loki · Prometheus"]
  end

  Clients -->|"REST + JWT"| GW
  Clients -.->|login| KC
  GW -->|"/api/**"| Services
  OS -->|"sync prices<br/>500 ms + breaker"| IS
  Services <-->|"outbox → Kafka<br/>idempotent consumers"| KAFKA
  Services --- PG
  Services --- RD
  SIM -->|GPS pings| KAFKA
  PS <-->|"REST + HMAC webhooks"| PSP
  Services -.->|OTLP| OBS
```

**How to read it:** solid lines are runtime calls or data, dotted lines are login/telemetry (the gateway also fetches Keycloak's JWKS and keeps rate-limit buckets in Redis); topic-level detail is in §4.7; the only synchronous service-to-service call is order →
inventory at placement (to price the cart and pick the store). Everything after the `202 Accepted` is asynchronous
over Kafka, written through each service's transactional outbox. The gateway is the only door from outside; services
also validate the JWT themselves (defence in depth, ADR-0012).

### Deployment (local, `make up-all`)

```mermaid
flowchart TB
  subgraph Host["MacBook (M1 Pro)"]
    subgraph VM["Docker Desktop VM — 8 CPU, 7.75 GiB"]
      subgraph infra["compose: infra (restart: unless-stopped)"]
        kafka["kafka<br/>volume kafkadata"]
        pg["postgres<br/>volume pgdata<br/>4 DBs + 4 users"]
        redis
        keycloak
        lgtm["otel-lgtm"]
      end
      subgraph apps["compose profile: apps (buildpacks images, mem_limit 768m, thc healthcheck)"]
        gateway & order & inventory & payment & dispatch & tracking & mockpsp["mock-psp"] & ridersim["rider-simulator"]
      end
    end
    k6["k6 / scripts on the host"]
  end
  k6 --> gateway
  apps --> infra
```

---

## 2. High-level design

```mermaid
flowchart TB
  subgraph L1["Experience layer"]
    A1["Customer: place order, track live"]
    A2["Rider app: go online, accept offer, pickup, deliver"]
    A3["Ops / admin: restock, dead letters, reconciliation"]
  end

  subgraph L2["Edge layer — gateway"]
    B1["AuthN: JWT (Keycloak, RS256, audience quickcart-api)"]
    B2["Rate limit: 5 orders/s per customer, burst 10 (Redis)"]
    B3["Per-route circuit breaker + bulkhead → fast 503 + Retry-After"]
    B4["ProblemDetail (RFC 9457) errors with a stable code"]
  end

  subgraph L3["Domain services — each owns its data"]
    C1["Order: idempotent intake, saga orchestration,<br/>timeouts, compensations, order history"]
    C2["Inventory: geo store lookup, prices,<br/>reserve/confirm/commit/release, hold expiry"]
    C3["Payment: authorize/capture/void with PSP,<br/>resolver for unknown outcomes, double-entry ledger, recon"]
    C4["Dispatch: nearest available rider (Redis GEO),<br/>offers with TTL, idempotent rider actions"]
    C5["Tracking: projection of order + rider state,<br/>SSE fan-out across instances, notifications"]
  end

  subgraph L4["Integration layer"]
    D1["Kafka: commands & events, key = orderId → per-order ordering"]
    D2["Transactional outbox (per service) + relay with bucket locks"]
    D3["Idempotent consumers: processed_events in the same transaction"]
    D4["Dead-letter topics + admin replay API"]
  end

  subgraph L5["Data layer"]
    E1["Postgres: source of truth, one DB per service"]
    E2["Redis: caches, indexes, ephemeral views — rebuildable"]
  end

  subgraph X["Cross-cutting"]
    X1["Observability: OTel traces through the outbox,<br/>Micrometer metrics, Loki logs, Grafana dashboard"]
    X2["Resilience: timeouts, retries with same idempotency key,<br/>breakers, bulkheads, saga timeouts"]
    X3["Proof: Testcontainers ITs, k6 load, chaos C1–C6,<br/>cross-database invariant checker"]
  end

  L1 --> L2 --> L3
  L3 <--> L4
  L3 --> L5
  X -.- L2 & L3 & L4
```

### Service responsibilities and contracts

```mermaid
flowchart LR
  subgraph order-service
    O1["POST /orders → 202 PENDING"]
    O2["Saga: Order aggregate + saga_instance"]
  end
  subgraph inventory-service
    I1["ReserveStock → StockReserved | StockReservationFailed"]
    I2["ConfirmReservation → ReservationConfirmed | ReservationExpired"]
    I3["CommitStock → StockCommitted"]
    I4["ReleaseStock → StockReleased"]
  end
  subgraph payment-service
    P1["AuthorizePayment → PaymentAuthorized | PaymentAuthorizationFailed"]
    P2["CapturePayment → PaymentCaptured"]
    P3["VoidPayment → PaymentVoided"]
  end
  subgraph dispatch-service
    D1["AssignRider → RiderAssigned | RiderAssignmentFailed"]
    D2["rider actions → OrderPickedUp, OrderDelivered"]
    D3["CancelAssignment → AssignmentCancelled<br/>(refused after pickup: re-announces OrderPickedUp)"]
  end
  subgraph tracking-service
    T1["order.events OrderStatusChanged<br/>dispatch.events, rider.locations → SSE"]
  end
  O2 -->|inventory.commands| I1 & I2 & I3 & I4
  O2 -->|payment.commands| P1 & P2 & P3
  O2 -->|dispatch.commands| D1 & D3
  I1 & I2 & I3 & I4 -->|inventory.events| O2
  P1 & P2 & P3 -->|payment.events| O2
  D1 & D2 & D3 -->|dispatch.events| O2
  O2 -->|order.events| T1
  D1 & D2 -->|dispatch.events| T1
```

**Key HLD decisions** (each has an ADR): orchestrated saga over choreography (0002) · outbox + relay (0003, 0007) ·
atomic conditional UPDATE for stock (0004) · JSON envelope (0005) · authorize at confirm, capture at pickup (0006) ·
DB per service (0001) · dead-letter admin (0011) · JWT at edge and in services (0012) · SSE over WebSockets (0013) ·
reconciliation semantics (0014) · idempotent rider actions (0015) · assignment as saga pivot (0016) · step timeouts >
Kafka failover (0017) · time-based breaker window (0018) · wake relay on commit (0019) · 10 % trace sampling (0020) · tokens in memory, rotating refresh (0021).

---

## 3. Sequence diagrams

### 3.1 Happy path, end to end

```mermaid
sequenceDiagram
  autonumber
  actor C as Customer
  participant GW as gateway
  participant O as order-service
  participant I as inventory
  participant K as Kafka
  participant P as payment
  participant PSP as mock-psp
  participant D as dispatch
  actor R as Rider (simulator)
  participant T as tracking

  C->>GW: POST /api/orders (JWT, Idempotency-Key, items, dropoff, card token)
  GW->>GW: verify JWT · rate limit (Redis) · breaker
  GW->>O: POST /orders
  O->>I: GET /stores/nearest + /prices (sync, 500 ms)
  I-->>O: store, unit prices
  Note over O: one DB transaction: orders + saga_instance(RESERVE_STOCK, deadline 20 s)<br/>+ history + outbox ReserveStock
  O-->>GW: 202 {orderId, PENDING}
  GW-->>C: 202
  O--)K: relay → inventory.commands ReserveStock
  K--)I: ReserveStock
  Note over I: UPDATE store_product SET reserved = reserved + q<br/>WHERE on_hand - reserved >= q (per line)<br/>reservation HELD, expires in 300 s, outbox StockReserved
  I--)K: inventory.events StockReserved
  K--)O: StockReserved → STOCK_RESERVED (step AUTHORIZE_PAYMENT, 45 s)
  O--)K: payment.commands AuthorizePayment
  K--)P: AuthorizePayment
  P->>PSP: POST /v1/authorizations (Idempotency-Key = paymentId:AUTHORIZE)
  PSP-->>P: 202 PENDING
  PSP--)P: webhook AUTHORIZATION_SUCCEEDED (HMAC)
  P--)K: payment.events PaymentAuthorized
  K--)O: PaymentAuthorized → CONFIRMED (step ASSIGN_RIDER, 10 min)
  O--)K: ConfirmReservation + AssignRider + order.events OrderStatusChanged
  K--)I: ConfirmReservation → ReservationConfirmed (hold no longer expires)
  K--)D: AssignRider
  D->>D: nearest AVAILABLE rider (Redis GEO riders:available) → offer, TTL 30 s
  R->>GW: GET /api/riders/{id}/offer, then POST .../accept
  GW->>D: accept
  D--)K: dispatch.events RiderAssigned
  K--)O: RiderAssigned → RIDER_ASSIGNED
  R->>GW: POST /api/riders/{id}/orders/{orderId}/pickup
  GW->>D: pickup
  D--)K: OrderPickedUp
  K--)O: OrderPickedUp → PICKED_UP
  O--)K: CommitStock + CapturePayment
  K--)I: CommitStock: on_hand -= q, reserved -= q → StockCommitted
  K--)P: CapturePayment → PSP capture → journal entry (balanced) → PaymentCaptured
  R->>GW: POST .../deliver
  GW->>D: deliver
  D--)K: OrderDelivered
  K--)O: OrderDelivered → DELIVERED (saga DONE)
  K--)T: OrderStatusChanged / RiderAssigned / rider.locations at every step
  T--)C: SSE events (status, rider position, ETA)
```

### 3.2 Outbox → Kafka → idempotent consumer (every arrow in 3.1 marked `--)` works like this)

```mermaid
sequenceDiagram
  autonumber
  participant BL as Business logic (producer service)
  participant DB1 as Producer DB
  participant RL as OutboxRelay (any instance)
  participant K as Kafka
  participant L as Listener (consumer service)
  participant DB2 as Consumer DB

  BL->>DB1: BEGIN
  BL->>DB1: state change (e.g. UPDATE orders)
  BL->>DB1: INSERT outbox (topic, key=orderId, bucket=hash(key)%N,<br/>payload envelope, headers incl. traceparent)
  BL->>DB1: COMMIT (both or neither)
  loop on commit (ADR-0019) + every 100 ms (batch 200)
    RL->>DB1: pg_try_advisory_xact_lock(bucket) — one relay per bucket (8 buckets)
    RL->>DB1: SELECT unpublished rows of the bucket ORDER BY seq
    RL->>K: send(key=orderId) acks=all, idempotent producer
    K-->>RL: ack
    RL->>DB1: UPDATE outbox SET published_at = now()
  end
  Note over RL,K: crash between send and UPDATE → row sent again (at-least-once)
  K->>L: record (read_committed)
  L->>DB2: BEGIN
  L->>DB2: INSERT processed_events(event_id) ON CONFLICT DO NOTHING
  alt first time
    L->>DB2: apply change + own outbox rows
  else duplicate
    L->>L: skip (already applied)
  end
  L->>DB2: COMMIT
  L->>K: commit offset (after the listener returns)
  Note over L,K: failure → retries with backoff → *.DLT (poison) → /admin/dlt replay
```

### 3.3 Flash sale — two buyers, one unit left

```mermaid
sequenceDiagram
  autonumber
  participant O as order-service
  participant I1 as inventory (consumer thread 1)
  participant I2 as inventory (consumer thread 2)
  participant DB as inventory_db (store_product FLASH-001: on_hand 100, reserved 99)

  O--)I1: ReserveStock(order A, FLASH-001 × 1)
  O--)I2: ReserveStock(order B, FLASH-001 × 1)
  I1->>DB: UPDATE store_product SET reserved = reserved + 1<br/>WHERE sku = 'FLASH-001' AND on_hand - reserved >= 1
  I2->>DB: same UPDATE (blocks on A's row lock)
  DB-->>I1: 1 row updated (reserved = 100)
  I1->>DB: INSERT reservation HELD + outbox StockReserved, COMMIT
  DB-->>I2: re-evaluates WHERE on the committed row: 100 - 100 >= 1 false → 0 rows
  I2->>DB: rollback lines · outbox StockReservationFailed(OUT_OF_STOCK), COMMIT
  I1--)O: StockReserved(A) → A continues
  I2--)O: StockReservationFailed(B) → B CANCELLED (STOCK_UNAVAILABLE)
  Note over DB: CHECK (reserved <= on_hand) as a second line of defence.<br/>Load test: 2,000 buyers / 100 units → exactly 100 sold.
```

### 3.4 Payment declined — compensation

```mermaid
sequenceDiagram
  autonumber
  participant O as order-service
  participant I as inventory
  participant P as payment
  participant PSP as mock-psp
  O--)P: AuthorizePayment (order is STOCK_RESERVED)
  P->>PSP: POST /v1/authorizations (tok_decline)
  PSP-->>P: 202 PENDING
  PSP--)P: webhook AUTHORIZATION_DECLINED (HMAC)
  P->>P: AUTH_FAILED
  P--)O: PaymentAuthorizationFailed(DECLINED)
  Note over O: → CANCELLING, pending {VOID_PAYMENT, RELEASE_STOCK}
  O--)P: VoidPayment
  O--)I: ReleaseStock
  P--)O: PaymentVoided (nothing held → void is a no-op answer)
  I--)O: StockReleased (reserved -= q)
  Note over O: all compensations acknowledged → CANCELLED (PAYMENT_DECLINED)
```

### 3.5 PSP timeout → AUTH_UNKNOWN → resolver (no double charge)

```mermaid
sequenceDiagram
  autonumber
  participant P as payment-service
  participant PSP as mock-psp
  participant RS as PaymentResolver (scheduled)
  participant O as order-service
  P->>P: payment AUTH_PENDING (committed before calling the PSP)
  P->>PSP: authorize, key paymentId:AUTHORIZE
  PSP--xP: timeout (2 s budget)
  P->>PSP: retry ×2, SAME key (PSP dedupes)
  PSP--xP: timeout
  P->>P: AUTH_UNKNOWN (money may or may not be held)
  loop every 10 s, payments stuck > 30 s
    RS->>PSP: GET /v1/authorizations/{key}
    alt PSP has it AUTHORIZED
      RS->>P: AUTHORIZED + outbox PaymentAuthorized
      P--)O: PaymentAuthorized
    else PSP never got it (404 AUTHORIZATION_NOT_FOUND)
      RS->>P: AUTH_FAILED + outbox PaymentAuthorizationFailed
    else PSP still unavailable
      RS->>RS: try again later
    end
  end
  Note over O,P: if the saga times out first it sends VoidPayment,<br/>a late PaymentAuthorized is answered with VoidPayment (money never stuck)
```

### 3.6 Rider timeout racing a pickup — the pivot (ADR-0016, bug B39)

```mermaid
sequenceDiagram
  autonumber
  participant O as order-service
  participant D as dispatch
  participant P as payment
  participant I as inventory
  actor R as Rider
  Note over O: CONFIRMED, rider search deadline passes
  O->>O: timeout → CANCELLING, pending {CANCEL_ASSIGNMENT, VOID_PAYMENT, RELEASE_STOCK}
  O--)D: CancelAssignment ONLY (assignment is the pivot)
  R->>D: pickup (already on the way)
  D->>D: assignment PICKED_UP
  D--)O: OrderPickedUp
  D->>D: CancelAssignment arrives: status PICKED_UP → refuse,<br/>re-announce OrderPickedUp (metric cancel_refused)
  O->>O: OrderPickedUp while CANCELLING with CANCEL_ASSIGNMENT pending<br/>→ abandon cancel → PICKED_UP ("PICKED_UP_BEFORE_CANCEL")
  O--)I: CommitStock
  O--)P: CapturePayment
  Note over O,P: before the fix all three compensations went out in parallel:<br/>payment voided + stock released while the rider delivered (delivered then refunded)
  alt dispatch cancelled it in time
    D--)O: AssignmentCancelled
    O--)P: VoidPayment
    O--)I: ReleaseStock
    Note over O: → CANCELLED
  end
```

### 3.7 Live tracking across instances

```mermaid
sequenceDiagram
  autonumber
  actor C as Browser
  participant GW as gateway
  participant T1 as tracking #1 (holds the SSE)
  participant T2 as tracking #2 (owns the partition)
  participant K as Kafka
  participant R as Redis
  C->>GW: GET /api/track/{orderId} (JWT, Accept: text/event-stream)
  GW->>T1: /orders/{id}/track
  T1->>R: HGETALL track:{orderId} (owner check: customerId)
  T1-->>C: SSE snapshot (status, rider, timeline)
  K--)T2: rider.locations (riderId → rider-order:{riderId})
  T2->>R: Lua: update track:{orderId} only if newer (statusAt / location time)
  T2->>R: PUBLISH track-updates:{orderId} (throttled 1/s per order)
  R--)T1: message (every instance subscribed to track-updates:*)
  T1-->>C: SSE event location / status
  loop every 15 s
    T1-->>C: ": heartbeat" comment
  end
  Note over T1,C: terminal status ends the stream · shutdown ends all streams (B42), client reconnects with backoff
```

### 3.8 Nightly reconciliation

```mermaid
sequenceDiagram
  autonumber
  participant J as ReconciliationService (nightly / POST /admin/reconciliation?date=)
  participant DB as payment_db
  participant PSP as mock-psp
  J->>DB: captures in our ledger for date D (journal_entry + ledger_line)
  J->>PSP: GET /v1/settlements?date=D (and D-1/D+1 for midnight edges)
  PSP-->>J: settlement lines (pspReference, amount, capturedAt)
  J->>J: match by pspReference
  Note over J: MATCHED · MISSING_IN_PSP · MISSING_IN_LEDGER · AMOUNT_MISMATCH
  J->>DB: upsert reconciliation_run(date, counts, report jsonb)
  Note over J: report only — humans decide (ADR-0014). Chaos C6: dropped lines all flagged.
```

---

## 4. Low-level design

### 4.1 Order saga state machine

```mermaid
stateDiagram-v2
  [*] --> PENDING: POST /orders (outbox ReserveStock)
  PENDING --> STOCK_RESERVED: StockReserved / AuthorizePayment
  PENDING --> CANCELLED: StockReservationFailed or 20 s timeout (ReleaseStock defensively)
  STOCK_RESERVED --> CONFIRMED: PaymentAuthorized / ConfirmReservation + AssignRider
  STOCK_RESERVED --> CANCELLING: PaymentAuthorizationFailed or 45 s timeout / VoidPayment + ReleaseStock
  CONFIRMED --> RIDER_ASSIGNED: RiderAssigned
  CONFIRMED --> CANCELLING: RiderAssignmentFailed or 10 min timeout / CancelAssignment first
  CONFIRMED --> CANCELLING: ReservationExpired
  RIDER_ASSIGNED --> PICKED_UP: OrderPickedUp / CommitStock + CapturePayment
  RIDER_ASSIGNED --> CANCELLING: ReservationExpired
  CANCELLING --> PICKED_UP: OrderPickedUp while CancelAssignment pending (pivot)
  CANCELLING --> CANCELLED: every pending compensation acknowledged
  PICKED_UP --> DELIVERED: OrderDelivered
  DELIVERED --> [*]
  CANCELLED --> [*]
  note right of RIDER_ASSIGNED
    30 min pickup / 60 min delivery deadlines
    raise alerts only (no auto-cancel)
  end note
  note left of CANCELLED
    late replies are compensated:
    StockReserved → ReleaseStock
    PaymentAuthorized → VoidPayment
    RiderAssigned → CancelAssignment
  end note
```

### 4.2 Payment, reservation and assignment state machines

```mermaid
stateDiagram-v2
  direction LR
  state Payment {
    [*] --> AUTH_PENDING
    AUTH_PENDING --> AUTHORIZED: PSP ok / webhook
    AUTH_PENDING --> AUTH_FAILED: declined (webhook)
    AUTH_PENDING --> AUTH_UNKNOWN: timeout / 5xx after retries
    AUTH_UNKNOWN --> AUTHORIZED: resolver finds it
    AUTH_UNKNOWN --> AUTH_FAILED: PSP never got it
    AUTHORIZED --> CAPTURE_PENDING: CapturePayment
    CAPTURE_PENDING --> CAPTURED: PSP capture (journal entry)
    AUTH_PENDING --> VOID_PENDING: VoidPayment
    AUTH_UNKNOWN --> VOID_PENDING: VoidPayment
    AUTHORIZED --> VOID_PENDING: VoidPayment
    VOID_PENDING --> VOIDED
  }
```

```mermaid
stateDiagram-v2
  direction LR
  state Reservation {
    [*] --> HELD: ReserveStock (all lines or none)
    HELD --> CONFIRMED: ConfirmReservation
    HELD --> EXPIRED: hold 300 s passed (ReservationExpiryJob)
    HELD --> RELEASED: ReleaseStock
    CONFIRMED --> RELEASED: ReleaseStock
    CONFIRMED --> COMMITTED: CommitStock (on_hand -= q)
  }
```

```mermaid
stateDiagram-v2
  direction LR
  state Assignment {
    [*] --> SEARCHING: AssignRider
    SEARCHING --> OFFERED: nearest available rider
    OFFERED --> SEARCHING: decline / offer TTL 30 s (TIMEOUT)
    OFFERED --> ASSIGNED: accept (idempotent)
    SEARCHING --> FAILED: search deadline
    ASSIGNED --> PICKED_UP: pickup (idempotent)
    PICKED_UP --> DELIVERED: deliver (idempotent)
    SEARCHING --> CANCELLED: CancelAssignment
    OFFERED --> CANCELLED: CancelAssignment
    ASSIGNED --> CANCELLED: CancelAssignment
    note right of PICKED_UP: CancelAssignment refused here (re-announce OrderPickedUp)
  }
```

### 4.3 order-service — classes

```mermaid
classDiagram
  direction LR
  class OrderController {
    +place(idempotencyKey, PlaceOrderRequest) 202
    +get(orderId) OrderView
    +list(customerId, page, size)
  }
  class PlaceOrderService {
    +place(customerId, key, dropoff, items, token) PlaceOrderResult
  }
  class InventoryClient {
    +nearestStore(GeoPoint)
    +prices(storeId, items)
    retry 3 → breaker (10 s window) → 500 ms
  }
  class OrderSagaOrchestrator {
    +onReply(EventEnvelope)
    +timeOut(orderId) boolean
  }
  class SagaTimeoutScanner {
    +scan() int
    every 1 s · lockIfDue row lock
  }
  class ReplyListener {
    on(EventEnvelope) inventory/payment/dispatch.events
  }
  class Order {
    -id, customerId, storeId
    -status: OrderStatus
    -step: SagaStep
    -stepDeadline
    -pendingCompensations: Set~Compensation~
    -riderId, cancelReason
    +place(...)$ Placed
    +apply(reply, now) Transition
    +onTimeout(now) Transition
    +total() Money
  }
  class Transition {
    from, to: OrderStatus
    commands: List~Record~
    outcome: ReplyOutcome
    reason
  }
  class SagaOutbox {
    +write(order, transition, causationId, at)
    topicFor(command)$
  }
  class OrderRepository {
    +insert(order, items, key, hash) boolean
    +findByIdempotencyKey(customer, key)
    +load(orderId) VersionedOrder
    +dueSagas(now, limit)
    +lockIfDue(orderId, now) boolean
    +update(order, expectedVersion)
    +appendHistory(...)
  }
  class OutboxWriter {
    +append(topic, key, payload, correlationId, causationId)
  }
  class IdempotentHandler {
    +handle(envelope, work) boolean
  }
  class OrderStatus {
    <<enum>>
    PENDING STOCK_RESERVED CONFIRMED RIDER_ASSIGNED
    PICKED_UP DELIVERED CANCELLING CANCELLED
  }
  class Compensation {
    <<enum>>
    CANCEL_ASSIGNMENT VOID_PAYMENT RELEASE_STOCK
  }
  OrderController --> PlaceOrderService
  PlaceOrderService --> InventoryClient
  PlaceOrderService --> OrderRepository
  PlaceOrderService --> SagaOutbox
  ReplyListener --> IdempotentHandler
  ReplyListener --> OrderSagaOrchestrator
  SagaTimeoutScanner --> OrderSagaOrchestrator
  OrderSagaOrchestrator --> OrderRepository
  OrderSagaOrchestrator --> Order
  OrderSagaOrchestrator --> SagaOutbox
  Order --> Transition
  Order --> OrderStatus
  Order --> Compensation
  SagaOutbox --> OutboxWriter
```

Design notes: `Order` is a pure domain object (no Spring, no I/O) — every saga rule is a unit test (`OrderTest`, 50
tests). The orchestrator does load → `apply` → `update(expectedVersion)` + history + outbox in one transaction;
optimistic version check + row lock (`lockIfDue`) make a reply and a timeout for the same order serialize.

### 4.4 messaging-support (shared library)

```mermaid
classDiagram
  direction LR
  class EventEnvelope {
    <<record>>
    eventId, eventType, version
    orderId/key, correlationId, causationId
    occurredAt, payload
  }
  class OutboxWriter {
    +append(topic, key, payload, correlationId, causationId) EventEnvelope
    bucketOf(key, buckets)$ int
  }
  class OutboxRelay {
    +publishPending() int
    publishBucket(bucket) int
    advisory lock per bucket
  }
  class OutboxScheduler
  class OutboxMaintenance {
    hourly: published outbox > 3 d, processed_events > 14 d
  }
  class TracePropagation {
    capture traceparent → outbox.headers
    restore on send
  }
  class IdempotentHandler {
    +handle(envelope, work) boolean
    processed_events in same tx
  }
  class MessagingKafkaAutoConfiguration {
    producer: acks=all, idempotence
    consumer: read_committed, manual commit,
    earliest, session 10 s / heartbeat 3 s
    DefaultErrorHandler → DLT
  }
  class DeadLetterPublisher
  class DeadLetterAdmin {
    list / replay / discard
  }
  OutboxScheduler --> OutboxRelay
  OutboxRelay --> TracePropagation
  OutboxWriter --> EventEnvelope
  OutboxRelay ..> EventEnvelope
  MessagingKafkaAutoConfiguration --> DeadLetterPublisher
  DeadLetterAdmin --> DeadLetterPublisher
```

### 4.5 inventory, payment, dispatch, tracking — classes

```mermaid
classDiagram
  direction TB
  class InventoryCommandListener
  class ReservationService {
    +reserve(env, ReserveStock)
    +confirm(env, ConfirmReservation)
    +release(env, ReleaseStock)
    +commit(env, CommitStock)
    +expireBatch(limit)
  }
  class ReservationRepository {
    +tryReserve(storeId, sku, qty) boolean
    +insertHeld(...)
    +transition(orderId, from, to)
    +releaseStock / commitStock
  }
  class StoreDirectory {
    +nearestServing(GeoPoint) Store
    cached store list, TTL
  }
  class CatalogService {
    prices · Redis cache
  }
  class ReservationExpiryJob
  InventoryCommandListener --> ReservationService
  ReservationService --> ReservationRepository
  ReservationExpiryJob --> ReservationService

  class PaymentCommandListener
  class PaymentService {
    +authorize(env, AuthorizePayment)
    +capture(env, CapturePayment)
    +voidPayment(env, VoidPayment)
  }
  class PspClient {
    authorize / capture / void / lookup / settlements
    Idempotency-Key = paymentId:OPERATION
  }
  class PspResilience {
    retry + breaker psp
  }
  class WebhookService {
    +signatureValid(body, sig)
    +handle(body) Outcome
  }
  class PaymentResolver {
    +resolveAll() int
    AUTH_UNKNOWN / *_PENDING → PSP lookup
  }
  class CaptureJournal {
    +forCapture(entryId, payment, bps)$ JournalEntry
  }
  class JournalEntry {
    lines: List~LedgerLine~
    debits == credits else UnbalancedJournalException
  }
  class ReconciliationService {
    +run(date) report
  }
  class LedgerInvariantJob
  PaymentCommandListener --> PaymentService
  PaymentService --> PspResilience
  PspResilience --> PspClient
  PaymentService --> CaptureJournal
  CaptureJournal --> JournalEntry
  PaymentResolver --> PspClient
  WebhookService --> PaymentService
  ReconciliationService --> PspClient

  class DispatchListeners
  class RiderController {
    online / offline / offer / accept / decline / pickup / deliver
  }
  class DispatchService {
    +assign(env, AssignRider)
    +tryOffer(assignment) boolean
    +accept / decline / pickup / deliver
    +expireOffer(orderId)
    +retrySearch(orderId)
    cancel: refused after pickup
  }
  class RiderIndex {
    +nearest(GeoPoint) riders
    +markAvailable / markUnavailable
    +recordLocation
    Redis GEO riders:available
  }
  class OfferExpiryJob
  class SearchRetryJob
  DispatchListeners --> DispatchService
  RiderController --> DispatchService
  DispatchService --> RiderIndex
  OfferExpiryJob --> DispatchService
  SearchRetryJob --> DispatchService

  class TrackingListeners
  class TrackingService {
    +onStatus(OrderStatusChanged)
    +onRiderAssigned(RiderAssigned)
    +onLocation(RiderLocationUpdated)
  }
  class TrackStore {
    Lua: newer-wins update of track:orderId
  }
  class TrackPublisher {
    PUBLISH track-updates:orderId
  }
  class SseHub {
    +open(orderId, timeout) SseEmitter
    +deliver(update)
    heartbeat · SmartLifecycle stop
  }
  class TrackController
  class NotificationSender {
    <<interface>>
  }
  TrackingListeners --> TrackingService
  TrackingService --> TrackStore
  TrackingService --> TrackPublisher
  TrackingService --> NotificationSender
  TrackPublisher ..> SseHub : Redis pub/sub to every instance
  TrackController --> SseHub
  TrackController --> TrackStore
```

### 4.6 Data model — one database per service

```mermaid
erDiagram
  orders ||--|| saga_instance : "drives"
  orders ||--o{ order_status_history : "audit"
  orders {
    uuid id PK
    text customer_id "unique with idempotency_key"
    uuid store_id
    text status
    jsonb items
    bigint items_subtotal_minor
    bigint delivery_fee_minor
    bigint total_minor "= subtotal + fee (CHECK)"
    char currency
    uuid rider_id
    text cancel_reason
    text idempotency_key
    char request_hash "SHA-256 of body"
    bigint version
  }
  saga_instance {
    uuid order_id PK
    text current_step
    timestamptz step_deadline "indexed for the scanner"
    text_array pending_compensations
    bigint version
  }
  order_status_history {
    bigserial id PK
    uuid order_id FK
    text from_status
    text to_status
    text reason
    timestamptz at
  }
```

```mermaid
erDiagram
  store ||--o{ store_product : "stocks"
  product ||--o{ store_product : "sold at"
  reservation ||--|{ reservation_line : "lines"
  store {
    uuid id PK
    text name
    double lat
    double lng
    int service_radius_m
    boolean active
  }
  product {
    text sku PK
    text name
    text category
  }
  store_product {
    uuid store_id PK
    text sku PK
    bigint price_minor
    int on_hand
    int reserved "CHECK 0 <= reserved <= on_hand"
  }
  reservation {
    uuid id PK
    uuid order_id "unique"
    uuid store_id
    text status "HELD CONFIRMED RELEASED COMMITTED EXPIRED"
    timestamptz expires_at
  }
  reservation_line {
    uuid reservation_id FK
    text sku
    int quantity
  }
```

```mermaid
erDiagram
  payment ||--o{ payment_attempt : "PSP calls"
  payment ||--o{ journal_entry : "on capture"
  journal_entry ||--|{ ledger_line : "balanced lines"
  ledger_account ||--o{ ledger_line : "posted to"
  payment {
    uuid id PK
    uuid order_id "unique"
    text customer_id
    uuid store_id
    bigint amount_minor
    char currency
    text status
    text psp_reference "unique"
    bigint version
  }
  payment_attempt {
    uuid id PK
    uuid payment_id FK
    text operation "AUTHORIZE CAPTURE VOID"
    text idempotency_key
    int http_status
    text outcome
    int latency_ms
  }
  psp_webhook_event {
    text psp_event_id PK "dedupe"
    jsonb payload
  }
  ledger_account {
    text code PK "PSP_CLEARING, MERCHANT_PAYABLE:store, PLATFORM_COMMISSION, DELIVERY_FEE_REVENUE"
    text type
  }
  journal_entry {
    uuid id PK
    uuid payment_id FK
  }
  ledger_line {
    bigserial id PK
    uuid journal_entry_id FK
    text account_code FK
    text direction "DEBIT CREDIT"
    bigint amount_minor "> 0"
  }
  reconciliation_run {
    uuid id PK
    date settlement_date "unique"
    int matched
    int missing_in_psp
    int missing_in_ledger
    int amount_mismatch
    jsonb report
  }
```

```mermaid
erDiagram
  rider ||--o{ assignment : "delivers"
  assignment ||--o{ offer_log : "offers"
  rider {
    uuid id PK
    text name
    uuid home_store_id
    text status "OFFLINE AVAILABLE OFFERED ASSIGNED"
    uuid current_order_id
    bigint version
  }
  assignment {
    uuid id PK
    uuid order_id "unique"
    uuid store_id
    text status
    uuid rider_id "one active per rider"
    int attempts
    timestamptz offer_expires_at
    timestamptz search_deadline
  }
  offer_log {
    bigserial id PK
    uuid assignment_id FK
    uuid rider_id
    text outcome "OFFERED ACCEPTED DECLINED TIMEOUT"
    timestamptz at
  }
```

```mermaid
erDiagram
  outbox {
    uuid id PK
    bigint seq "publish order"
    text topic
    text message_key "orderId"
    smallint bucket "hash(key) % N"
    text event_type
    jsonb payload "EventEnvelope"
    jsonb headers "traceparent"
    timestamptz published_at "null = pending"
  }
  processed_events {
    uuid event_id PK "consumer dedupe"
    timestamptz processed_at
  }
  dead_letter_action {
    text dlt_topic PK
    int dlt_partition PK
    bigint dlt_offset PK
    text action "REPLAYED DISCARDED"
  }
```
_The last three tables exist in every service database (messaging-support's Flyway migrations)._

### 4.7 Kafka topic map

```mermaid
flowchart LR
  O1[order-service]
  I1[inventory-service]
  P1[payment-service]
  D1[dispatch-service]
  S1[rider-simulator]

  IC[["inventory.commands<br/>ReserveStock · ConfirmReservation<br/>CommitStock · ReleaseStock"]]
  IE[["inventory.events<br/>StockReserved · StockReservationFailed<br/>ReservationConfirmed · ReservationExpired<br/>StockCommitted · StockReleased"]]
  PC[["payment.commands<br/>AuthorizePayment · CapturePayment<br/>VoidPayment"]]
  PE[["payment.events<br/>PaymentAuthorized · PaymentAuthorizationFailed<br/>PaymentCaptured · PaymentVoided"]]
  DC[["dispatch.commands<br/>AssignRider · CancelAssignment"]]
  DE[["dispatch.events<br/>RiderAssigned · RiderAssignmentFailed<br/>OrderPickedUp · OrderDelivered<br/>AssignmentCancelled"]]
  OE[["order.events<br/>OrderStatusChanged"]]
  RL[["rider.locations (key riderId)<br/>RiderLocationUpdated"]]

  O2[order-service]
  I2[inventory-service]
  P2[payment-service]
  D2[dispatch-service]
  T2[tracking-service]

  O1 --> IC --> I2
  I1 --> IE --> O2
  O1 --> PC --> P2
  P1 --> PE --> O2
  O1 --> DC --> D2
  D1 --> DE --> O2
  DE --> T2
  O1 --> OE --> T2
  S1 --> RL --> D2
  RL --> T2
```
Producers on the left, consumers on the right. All topics: 6 partitions, key = orderId (riderId for `rider.locations`) → every message about one order is
processed in order by one consumer at a time. Envelope: `eventId` (dedupe), `eventType` + `version`, `correlationId`
(the order), `causationId` (the message that caused it).

### 4.8 Redis keys

| Key | Type | Owner | Purpose |
|---|---|---|---|
| `request_rate_limiter.{sub}.*` | string | gateway | token bucket per customer (5/s, burst 10) |
| catalog / store cache | string | inventory | prices and store list; Postgres is the truth |
| `riders:available` | GEO | dispatch | nearest available riders to the store |
| `rider:last:{riderId}` | string | dispatch | last GPS position |
| `track:{orderId}` | hash | tracking | live view: status, statusAt, rider, location, customerId |
| `rider-order:{riderId}` | string | tracking | which order a location ping belongs to |
| `track-throttle:*`, `notified:*` | string (SET NX, TTL) | tracking | 1 push/s per order; notify once per status |
| `track-updates:{orderId}` | pub/sub channel | tracking | fan-out to the instance holding the SSE stream |

Everything in Redis is rebuildable from Postgres or the next event; losing Redis degrades, never corrupts.
