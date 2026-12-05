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
Requires Java 21 and Docker.
```bash
make up                 # Kafka, Postgres (host port 5442), Redis, Keycloak, Kafka UI, Grafana
./mvnw -q verify        # unit + Testcontainers integration tests
./mvnw -pl services/order-service spring-boot:run
```
Kafka UI: http://localhost:8089 · Grafana: http://localhost:3000 · progress: [docs/progress.md](docs/progress.md)

## Tech
Java 21 · Spring Boot · Spring Cloud Gateway · Spring Kafka · Postgres · Flyway · Redis · Keycloak ·
Resilience4j · OpenTelemetry · Grafana · Testcontainers · k6 · Docker · Kubernetes (kind, Helm, Strimzi, CloudNativePG)
