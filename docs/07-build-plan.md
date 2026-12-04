# 07 — Build Plan (week by week)

Each phase ends with something demo-able, a green build, and an interview-notes entry.
Prompts for each task are in `docs/08-claude-code-prompts.md`. Track status in `docs/progress.md`.

## Phase 0 — Foundation (2–3 days)
- 0.1 Maven parent + module skeletons (all services, libs, tools), Spring Boot app class + actuator each
- 0.2 `infra/docker-compose.yml`, Postgres init, Makefile, `.env.example`, `.gitignore`
- 0.3 `libs/event-contracts` with all records + registry + round-trip test
- 0.4 `libs/messaging-support`: outbox, relay, idempotent handler, Kafka auto-config + ITs
- 0.5 GitHub Actions CI + README skeleton
**Exit:** `make up && ./mvnw verify` green; outbox IT passes.

## Phase 1 — Happy path end-to-end (week 1–2)
- 1.1 inventory: schema, seed, catalog/nearest/prices APIs
- 1.2 inventory: ReserveStock/Confirm/Release/Commit consumers + expiry job + concurrency ITs
- 1.3 order: domain + state machine (pure, unit-tested incl. late replies)
- 1.4 order: POST/GET API with idempotency + inventory client
- 1.5 order: saga orchestrator + reply listeners + outbox commands
- 1.6 mock-psp (happy behavior + webhooks + HMAC)
- 1.7 payment: authorize/capture/void + webhooks + ledger posting
- 1.8 dispatch: riders, GEO index, matching, offer/accept, pickup/deliver
- 1.9 rider-simulator (basic)
- 1.10 e2e smoke: order → DELIVERED with all services running locally
**Exit:** scripted demo — curl an order, watch it reach DELIVERED in Kafka UI + logs.

## Phase 2 — Failure handling (week 3)
- 2.1 saga timeout scanner + compensation tracking (CANCELLING → CANCELLED)
- 2.2 late-reply handling ITs
- 2.3 payment: Resilience4j, AUTH_UNKNOWN resolver, duplicate webhook dedupe
- 2.4 mock-psp chaos knobs
- 2.5 dispatch: offer timeout, decline, no-riders failure, CancelAssignment
- 2.6 DLT handling + `GET /admin/dlt` peek endpoint in each service (or Kafka UI only — decide & ADR)
- 2.7 invariant checker
**Exit:** every failure in the saga step table has a passing IT.

## Phase 3 — Edge, real-time, security (week 4)
- 3.1 gateway routes, JWT, rate limiting, correlation id
- 3.2 Keycloak realm + resource-server config in every service
- 3.3 tracking-service: consumers, Redis state, SSE, pub/sub fan-out
- 3.4 demo tracking page (Leaflet)
- 3.5 payment reconciliation job + report endpoint
**Exit:** open the tracking page, place an order, watch the rider move to delivery.

## Phase 4 — Prove it (week 5)
- 4.1 OTel agent + lgtm in compose, trace through outbox verified
- 4.2 custom metrics + Grafana dashboard JSON
- 4.3 Buildpacks images + `--profile apps` compose
- 4.4 k6 flash-sale + steady-state; results in `docs/results.md`
- 4.5 chaos scenarios C1–C6 with recordings
**Exit:** README has numbers, screenshots, a trace image, and a 60–90s demo video link.

## Phase 5 — Kubernetes & polish (week 6, optional)
- 5.1 Helm umbrella chart + kind setup script
- 5.2 Strimzi + CloudNativePG manifests
- 5.3 HPA + scale order-service to 3 replicas under load, show partition rebalancing
- 5.4 README final pass, architecture diagram image, LinkedIn post draft

## Stretch (only if time remains)
Customer cancellation before pickup; refunds (ledger reversal); Avro + Schema Registry; Debezium outbox; multi-region notes.

## Scope guard
If you're behind by > 1 week, drop Phase 5 and the tracking page polish. Never drop Phase 4 —
the numbers and the chaos demo are what make this project stand out.
