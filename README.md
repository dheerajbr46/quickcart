# QuickCart — Quick-Commerce Platform (Spring Boot · Kafka · Postgres · Redis)

<!-- Replace <owner> once the repository is on GitHub. -->
![CI](https://github.com/<owner>/quickcart/actions/workflows/ci.yml/badge.svg)

10-minute grocery delivery backend: 6 Spring Boot microservices coordinating orders, stock, payments
and rider dispatch through Kafka, with a live tracking map.

<!-- 60–90s demo video / GIF here -->

## Highlights
- **Zero oversell under a flash sale:** <N> concurrent buyers, 100 units → exactly 100 orders. p99 reserve latency <X> ms.
- **Saga orchestration** across inventory, payment and dispatch with timeouts and compensations.
- **Transactional outbox + idempotent consumers** — exactly-once *effects* on top of at-least-once delivery.
- **Payments done properly:** idempotency keys, unknown-state resolution, double-entry ledger, daily reconciliation.
- **Geo matching** of riders with Redis GEO + race-free DB claim.
- **Observable:** one OpenTelemetry trace across HTTP and Kafka hops; Grafana dashboards.
- **Chaos-tested:** services killed mid-saga, flaky PSP, duplicate webhooks — invariants hold.

## Architecture
<!-- diagram image -->
See [docs/01-architecture.md](docs/01-architecture.md) and the [ADRs](docs/adr).

## Results
| Scenario | Result |
|---|---|
| Flash sale (<N> VUs, 100 units) | <…> |
| Steady state | <…> orders/s, p95 order→confirmed <…> |
| Chaos C1–C6 | all invariants held — [details](docs/results.md) |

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
