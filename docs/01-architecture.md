# 01 — Architecture

Full diagram set (end-to-end, HLD, 8 sequence diagrams, state machines, class and ER diagrams): [diagrams.md](diagrams.md).

## Context diagram
```mermaid
flowchart LR
  C[Customer client / k6] -->|REST + JWT| GW[gateway :8080]
  R[rider-simulator :8091] -->|REST| GW
  GW --> OS[order-service :8081]
  GW --> IS[inventory-service :8082]
  GW --> DS[dispatch-service :8084]
  GW --> TS[tracking-service :8085]
  OS <-->|commands / replies| K[(Kafka)]
  IS <--> K
  PS[payment-service :8083] <--> K
  DS <--> K
  TS <-- events --- K
  R -->|rider.locations| K
  PS <-->|REST + webhooks| PSP[mock-psp :8090]
  OS --- PG1[(order_db)]
  IS --- PG2[(inventory_db)]
  PS --- PG3[(payment_db)]
  DS --- PG4[(dispatch_db)]
  IS --- RD[(Redis)]
  DS --- RD
  TS --- RD
  GW --- RD
  GW --- KC[Keycloak :8180]
```

## Services at a glance
| Service | Owns | Sync API (via gateway) | Consumes | Produces |
|---|---|---|---|---|
| gateway | routing, authN, rate limits | all `/api/**` | — | — |
| order-service | orders, saga state | `POST /api/orders`, `GET /api/orders/{id}` | `inventory.events`, `payment.events`, `dispatch.events` | `inventory.commands`, `payment.commands`, `dispatch.commands`, `order.events` |
| inventory-service | stores, catalog, stock, reservations | `GET /api/stores/nearest`, `GET /api/stores/{id}/products` | `inventory.commands` | `inventory.events` |
| payment-service | payments, ledger, PSP calls, recon | `GET /api/payments/{orderId}` (+ PSP webhook, internal) | `payment.commands` | `payment.events` |
| dispatch-service | riders, assignments | rider endpoints: offers, accept, pickup, deliver | `dispatch.commands`, `rider.locations` | `dispatch.events` |
| tracking-service | live views, notifications | `GET /api/track/{orderId}` (SSE; service path `/orders/{id}/track`), static UI | `order.events`, `dispatch.events`, `rider.locations` | — |

## Happy-path order flow
```mermaid
sequenceDiagram
  participant C as Customer
  participant O as order-service
  participant I as inventory
  participant P as payment
  participant PSP as mock-psp
  participant D as dispatch
  participant Rd as rider
  C->>O: POST /orders (items, location, paymentToken, Idempotency-Key)
  O->>O: Order PENDING (+ outbox ReserveStock)
  O-->>C: 202 {orderId, status: PENDING}
  O->>I: ReserveStock
  I-->>O: StockReserved
  O->>P: AuthorizePayment
  P->>PSP: POST /authorizations
  PSP-->>P: webhook AUTHORIZED
  P-->>O: PaymentAuthorized
  O->>I: ConfirmReservation
  O->>O: CONFIRMED (+ order.events OrderConfirmed)
  O->>D: AssignRider
  D->>Rd: offer (30s)
  Rd->>D: accept
  D-->>O: RiderAssigned
  Rd->>D: pickup
  D-->>O: OrderPickedUp
  O->>I: CommitStock
  O->>P: CapturePayment
  Rd->>D: deliver
  D-->>O: OrderDelivered
  O->>O: DELIVERED
```
Failure paths and compensations: see `04-order-saga.md`.

## Key design decisions (details in ADRs)
- **Orchestrated saga** in order-service (ADR-0002), not choreography.
- **Transactional outbox** with a polling relay; per-key bucket locks keep order across relays (ADR-0003, ADR-0007).
- **Atomic conditional UPDATE** for stock reservation instead of optimistic locking (ADR-0004).
- **JSON events + versioned envelope**; Avro/Schema Registry is a documented upgrade path (ADR-0005).
- **Authorize at confirm, capture at pickup** (ADR-0006).
- **Database per service**, one Postgres container locally (ADR-0001).

## Ports & local endpoints
| Component | Port |
|---|---|
| gateway | 8080 |
| order / inventory / payment / dispatch / tracking | 8081 / 8082 / 8083 / 8084 / 8085 |
| mock-psp / rider-simulator | 8090 / 8091 |
| Kafka (host) | 9092 |
| Kafka UI | 8089 |
| Postgres (host; 5432 inside the compose network) | 5442 |
| Redis | 6379 |
| Keycloak | 8180 |
| Grafana (otel-lgtm) / OTLP gRPC / OTLP HTTP | 3000 / 4317 / 4318 |
