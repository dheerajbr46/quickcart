# 00 — Overview

## One-liner
QuickCart is a quick-commerce backend: customers order groceries from the nearest **dark store**
(a small local warehouse), pay, and a nearby rider delivers within minutes while the customer
watches the rider move on a live map.

## Why this project (the interview story)
It forces the hard distributed-systems problems that real companies face:

| Problem | Where it shows up | What we demonstrate |
|---|---|---|
| Contention on scarce stock | Flash sale: 5,000 users, 100 units | Atomic conditional updates, zero oversell, measured |
| Distributed transaction | Order spans inventory, payment, dispatch | Orchestrated saga + compensations + timeouts |
| Dual-write problem | DB update + Kafka publish | Transactional outbox |
| At-least-once delivery | Kafka redelivery, PSP duplicate webhooks | Idempotent consumers, idempotency keys |
| Unreliable third party | Payment gateway timeouts/failures | Resilience4j, unknown-state polling, reconciliation |
| Geo matching | Nearest available rider | Redis GEO + DB conditional assignment |
| Real-time fan-out | Live rider tracking | Kafka → SSE, Redis pub/sub across instances |
| Observability | Debugging across async hops | OpenTelemetry traces through Kafka, Grafana dashboards |

## In scope
- 6 services: gateway, order, inventory, payment, dispatch, tracking
- 2 tools: mock-psp (fake payment gateway), rider-simulator
- Double-entry ledger + daily reconciliation against PSP settlement report
- Local stack via docker compose; optional Kubernetes (kind + Helm) deployment (Phase 5, not built yet)
- Load tests (k6), chaos demos, tracing, dashboards, ADRs
- A tiny static tracking page (Leaflet map) served by tracking-service, for the demo video

## Explicit non-goals (do NOT build)
- Real payment gateway integration, real SMS/email (log-based notifier only)
- Mobile apps, admin dashboards, rich frontend
- Cart service (client sends items with the order), user profile service (Keycloak holds users)
- ML ETAs (ETA = haversine distance / fixed speed), dynamic pricing, coupons
- Refunds (stretch goal only, see build plan)

## Success criteria (put these numbers in the README)
- Flash-sale test: N concurrent buyers on a SKU with 100 units → exactly 100 successful
  reservations, 0 oversell, p99 reserve latency reported.
- Steady state: sustained orders/sec with p95 end-to-end (order placed → CONFIRMED) reported.
- Chaos: kill payment-service mid-saga → every order ends DELIVERED-path or CANCELLED with
  stock released and payment voided. No stuck orders after recovery.
- One trace screenshot spanning gateway → order → Kafka → inventory/payment → back.
