# QuickCart — Quick-Commerce Platform (Spring Boot · Kafka · Postgres · Redis)

<!-- Replace <owner> once the repository is on GitHub. -->
![CI](https://github.com/<owner>/quickcart/actions/workflows/ci.yml/badge.svg)

10-minute grocery delivery backend: 6 Spring Boot microservices coordinating orders, stock, payments
and rider dispatch through Kafka, with a live tracking map.

<!-- 60–90s demo video / GIF here -->

## Highlights
- **Zero oversell under a flash sale:** 2,000 buyers in 10 s, 100 units → exactly 100 sold, 12 late orders cancelled by the saga.
- **Saga orchestration** across inventory, payment and dispatch with timeouts and compensations.
- **Transactional outbox + idempotent consumers** — exactly-once *effects* on top of at-least-once delivery.
- **Payments done properly:** idempotency keys, unknown-state resolution, double-entry ledger, daily reconciliation.
- **Geo matching** of riders with Redis GEO + race-free DB claim.
- **Observable:** one OpenTelemetry trace across HTTP and Kafka hops; Grafana dashboards.
- **Chaos-tested:** services killed mid-saga, flaky PSP, duplicate webhooks — invariants hold.

## Architecture
<!-- diagram image -->
See [docs/01-architecture.md](docs/01-architecture.md), the [diagrams](docs/diagrams.md) (end-to-end, HLD, sequences, LLD) and the [ADRs](docs/adr).

## Results
Measured on a laptop (M1 Pro, everything in one 7.75 GiB Docker VM, 100 % tracing) — [details and limits](docs/results.md).

| Scenario | Result |
|---|---|
| Flash sale (2,000 buyers / 10 s, 100 units) | **100 sold, 0 oversold** (every run, incl. Kafka killed) |
| Steady state | 20 orders/s with 99.9 % accepted; POST p95 0.8 s; placed → CONFIRMED p50 1.4 s |
| Chaos C1–C6 | No invariant broken; instance crash loses no orders after ADR-0017 |
| Bugs found by load + chaos | B36–B42 (retry safety, bulkhead, broker persistence, saga pivot, stale connections, failover gap, SSE shutdown) |

## Run locally
Requires Java 21 and Docker (≈8 GB for Docker to run everything). Copy `.env.example` to `.env` first.
```bash
make up                 # infra: Kafka, Postgres (host 5442), Redis, Keycloak, Kafka UI, Grafana/Tempo/Loki
./mvnw -q verify        # unit + Testcontainers integration tests

# Either: every app as a local JVM (fast rebuilds), with the OpenTelemetry agent if `make otel-agent` was run
make otel-agent && make apps          # logs in .run/, `make apps-stop`
# Or: every app in a container (Buildpacks images, no Dockerfiles)
make images && make up-all            # `make down-all`

make smoke              # one order end to end, through Keycloak + the gateway
```
| | |
|---|---|
| Live tracking page (log in as `customer1`) | http://localhost:8085 |
| API (gateway) | http://localhost:8080/api |
| Grafana — dashboard "QuickCart", traces, logs | http://localhost:3000 |
| Kafka UI | http://localhost:8089 |
| Keycloak | http://localhost:8180 |

Progress: [docs/progress.md](docs/progress.md) · every bug found and fixed: [docs/bug-log.md](docs/bug-log.md)

## Tech
Java 21 · Spring Boot · Spring Cloud Gateway · Spring Kafka · Postgres · Flyway · Redis · Keycloak ·
Resilience4j · OpenTelemetry · Grafana · Testcontainers · k6 · Docker · Kubernetes (kind, Helm, Strimzi, CloudNativePG)
