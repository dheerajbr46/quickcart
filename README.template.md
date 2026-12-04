# QuickCart — Quick-Commerce Platform (Spring Boot · Kafka · Postgres · Redis)

![CI](<badge-url>)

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
```bash
make up && ./mvnw -q verify
# then start services (see docs) or: make up-all
```

## Tech
Java 21 · Spring Boot · Spring Cloud Gateway · Spring Kafka · Postgres · Flyway · Redis · Keycloak ·
Resilience4j · OpenTelemetry · Grafana · Testcontainers · k6 · Docker · Kubernetes (kind, Helm, Strimzi, CloudNativePG)
