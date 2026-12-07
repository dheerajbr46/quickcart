# QuickCart — Quick-Commerce Platform (Spring Boot · Kafka · Postgres · Redis)

![CI](https://github.com/dheerajbr46/quickcart/actions/workflows/ci.yml/badge.svg)

10-minute grocery delivery backend: 6 Spring Boot microservices coordinating orders, stock, payments
and rider dispatch through Kafka, with a live tracking map.

![Placing an order and following it live: placed → rider assigned → out for delivery → delivered](docs/demo/happy-path.gif)

*The live tracking page (Keycloak login, SSE updates, rider on the map). Full recording:
[docs/demo/video/happy-path.webm](docs/demo/video/happy-path.webm) · every negative scenario: [docs/demo](docs/demo).*

## Highlights
- **Zero oversell under a flash sale:** 2,000 buyers in 10 s, 100 units → exactly 100 sold, 12 late orders cancelled by the saga.
- **Saga orchestration** across inventory, payment and dispatch with timeouts and compensations.
- **Transactional outbox + idempotent consumers** — exactly-once *effects* on top of at-least-once delivery.
- **Payments done properly:** idempotency keys, unknown-state resolution, double-entry ledger, daily reconciliation.
- **Geo matching** of riders with Redis GEO + race-free DB claim.
- **Observable:** one OpenTelemetry trace across HTTP and Kafka hops; Grafana dashboards.
- **Chaos-tested:** services killed mid-saga, flaky PSP, duplicate webhooks — invariants hold.

## Architecture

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

**How an order flows:** `POST /api/orders` → the gateway checks the JWT and rate limit → order-service prices the cart
(the only synchronous call, to inventory), saves the order and a `ReserveStock` command in one transaction, and
answers `202 PENDING`. From there the saga runs over Kafka: inventory reserves stock → payment authorizes with the PSP
→ dispatch offers the order to the nearest rider → pickup (stock committed, payment captured) → delivered. Any
failure or timeout triggers compensations (release stock, void payment, cancel the rider). The tracking service
streams every step and the rider's position to the browser over SSE.

| Service | Port | Owns | Talks to |
|---|---|---|---|
| gateway | 8080 | routing, JWT check, rate limits, breakers | all services (HTTP), Redis, Keycloak |
| order-service | 8081 | orders, saga state (order_db) | inventory (HTTP), Kafka |
| inventory-service | 8082 | stores, catalog, stock, reservations (inventory_db) | Kafka, Redis |
| payment-service | 8083 | payments, double-entry ledger, reconciliation (payment_db) | Kafka, mock-psp |
| dispatch-service | 8084 | riders, assignments, offers (dispatch_db) | Kafka, Redis GEO |
| tracking-service | 8085 | live view, SSE, demo page | Kafka, Redis |
| mock-psp | 8090 | fake payment gateway with failure injection | payment-service (webhooks) |
| rider-simulator | 8091 | 20 simulated riders (configurable): GPS pings, accept, pickup, deliver | gateway, Kafka |

More: [docs/01-architecture.md](docs/01-architecture.md) · [all diagrams](docs/diagrams.md) (end-to-end, HLD,
8 sequence diagrams, state machines, class and ER diagrams) · [ADRs](docs/adr) — why each design choice was made.

## Results
Measured on a laptop (M1 Pro, everything in one 7.75 GiB Docker VM, 10 % trace sampling) — [details and limits](docs/results.md).

| Scenario | Result |
|---|---|
| Flash sale (2,000 buyers / 10 s, 100 units) | **100 sold, 0 oversold** (every run, incl. Kafka killed) |
| Steady state | 20 orders/s: 99.9 % accepted, POST p95 0.7 s, placed → CONFIRMED p50 0.27 s (ADR-0019/0020: was 36–85 % accepted, p50 0.9–2.1 s) |
| Chaos C1–C6 | No invariant broken; instance crash loses no orders after ADR-0017 |
| Bugs found by load + chaos | B36–B42 (retry safety, bulkhead, broker persistence, saga pivot, stale connections, failover gap, SSE shutdown) |

## Getting started — run it end to end

### 1. Prerequisites
| Tool | Version | Needed for |
|---|---|---|
| Docker Desktop (or Docker Engine + Compose v2) | recent | everything. **Give Docker ≥ 8 GB of memory (12 GB recommended)** — Settings → Resources |
| Java (JDK) | 21 | building and testing (Maven comes with the repo: `./mvnw`) |
| `make`, `curl`, `jq` | any | the Makefile targets and scripts (`brew install jq` on macOS) |
| `uuidgen` | any | scripts (built into macOS; Linux: `apt install uuid-runtime`) |
| [k6](https://k6.io) | ≥ 1.0 | load and chaos tests only (`brew install k6`) |
| Node.js + Playwright | any | only the browser recording in `make demo` |

These ports must be free: 3000, 4317, 4318, 5442, 6379, 8080–8085, 8089–8091, 8180, 9092.

### 2. Configure
```bash
git clone https://github.com/dheerajbr46/quickcart.git && cd quickcart
cp .env.example .env        # local-only secrets; .env is gitignored
```
`.env` sets the Postgres/Keycloak admin passwords, the PSP webhook secret, the **password of every seed user**
(`SEED_USER_PASSWORD`) and the load-test client secret. The defaults work; change them if you like before the first
`make up` (Keycloak imports the realm with these values on first start).

### 3. Start the infrastructure
```bash
make up
```
Starts Kafka (+ creates all topics), Postgres (4 databases, one user each), Redis, Keycloak (realm `quickcart` with
seed users), Kafka UI and Grafana/Tempo/Loki/Prometheus, and **waits until every container is healthy** (first run
pulls images: a few minutes). Check with `docker compose -f infra/docker-compose.yml ps`.

### 4. Build and run the tests (optional but recommended)
```bash
./mvnw -q verify            # unit tests + Testcontainers integration tests (needs Docker; ~10 min)
```
Testcontainers starts its own Kafka/Postgres/Redis, so this does not touch the stack from step 3.

### 5. Start the applications — pick one
**A. Everything in containers (recommended, closest to production)**
```bash
make images                 # builds 8 OCI images with Buildpacks (no Dockerfiles); ~1 min per app the first time
make up-all                 # infra + all apps; returns when every app is healthy
```
**B. Apps as local JVMs (fast edit–run loop)**
```bash
make otel-agent             # optional: downloads the OpenTelemetry agent (traces/logs in Grafana)
make apps                   # builds jars, starts 8 JVMs, waits until ready; logs in .run/
```
Don't run both at once — they use the same ports.

### 6. Check it works — one order end to end
```bash
make smoke
```
Logs in as `customer1`, places an order through the gateway and follows it until `DELIVERED` (≈ 20–30 s), printing
the server-side status history: `PENDING → STOCK_RESERVED → CONFIRMED → RIDER_ASSIGNED → PICKED_UP → DELIVERED`.
Payment-declined path: `TOKEN=tok_decline EXPECT=CANCELLED make smoke`.

### 7. Use it
**In the browser:** open http://localhost:8085, log in as `customer1` (password = `SEED_USER_PASSWORD` from `.env`),
click **Place a demo order** and watch the status timeline and the rider moving on the map.

**With the API:**
```bash
set -a; . ./.env; set +a
TOKEN=$(curl -s -X POST localhost:8180/realms/quickcart/protocol/openid-connect/token \
  -d grant_type=password -d client_id=quickcart-loadtest --data-urlencode "client_secret=$LOADTEST_CLIENT_SECRET" \
  -d username=customer1 --data-urlencode "password=$SEED_USER_PASSWORD" | jq -r .access_token)

# place an order (the Idempotency-Key makes retries safe: same key → same order)
ORDER=$(curl -s -X POST localhost:8080/api/orders -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H "Idempotency-Key: $(uuidgen)" \
  -d '{"dropoff":{"lat":17.445,"lng":78.352},"items":[{"sku":"DAIRY-001","quantity":2}],"paymentMethodToken":"tok_visa"}' \
  | jq -r .orderId)

curl -s localhost:8080/api/orders/$ORDER -H "Authorization: Bearer $TOKEN" | jq '{status, history}'   # poll
curl -N localhost:8080/api/track/$ORDER -H "Authorization: Bearer $TOKEN"                            # live SSE
```
Errors are RFC 9457 `ProblemDetail` JSON with a stable `code` (e.g. `OUT_OF_STOCK`, `NO_STORE_IN_RANGE`,
`IDEMPOTENCY_KEY_REUSED`). Use `paymentMethodToken: "tok_decline"` to see a cancellation with compensations.

**Seed users** (all with `SEED_USER_PASSWORD`): `customer1`–`customer5`, `shopper1`–`shopper1000` (customers for
load tests), `rider1`–`rider30` (the simulator drives the first 20), `ops1` (ops), `admin1` (admin + ops).

### 8. Look inside
| What | Where |
|---|---|
| Grafana: dashboard **QuickCart**, traces (Tempo), logs (Loki) | http://localhost:3000 (admin / admin if asked) |
| Kafka UI: topics, messages, consumer lag | http://localhost:8089 |
| Keycloak admin console | http://localhost:8180 (`KEYCLOAK_ADMIN` / `KEYCLOAK_ADMIN_PASSWORD`) |
| Databases | `make psql-order` · `psql-inventory` · `psql-payment` · `psql-dispatch` |
| Cross-service consistency check | `make check-invariants` (exit 0 = no oversell, ledger balanced, …) |

### 9. Failure scenarios, load and chaos (needs `make up-all`)
```bash
make demo                   # 11 negative API scenarios → docs/demo/scenarios.txt (declined card, out of stock,
                            #   validation, idempotent retry, 401/403/404, rate limit) + browser recording
                            #   (browser part needs PLAYWRIGHT_MODULE=<path to node_modules/playwright>)
load-tests/flash-sale.sh    # 2,000 buyers race for 100 units; verdict from the databases (VUS=500 for a small box)
RATES=5,10,20 load-tests/steady-state.sh   # constant arrival rate, latency per stage
make chaos C=C1             # C1 kill payment · C2 flaky PSP · C3 duplicate webhooks · C4 freeze Postgres
make chaos C=all            # C5 kill one of two order-services · C6 reconciliation; each ends with check-invariants
```
Results and what they mean: [docs/results.md](docs/results.md). Recordings: [docs/demo](docs/demo).

### 10. Stop and clean up
```bash
make down-all               # stop apps + infra (data kept in volumes)   — or `make apps-stop` + `make down` for option B
make reset                  # stop and DELETE all data (Postgres, Kafka volumes) for a fresh start
```

### Troubleshooting
| Symptom | Fix |
|---|---|
| Containers restart / exit 137, Kafka disappears | Docker is out of memory: raise it to ≥ 8 GB (12 GB for load tests), then `make up-all` |
| `make up` fails: port already in use | Stop whatever uses the port (often a local Postgres/Redis) or the other run mode (`make apps-stop` / `make down-all`) |
| First orders after a start get `503 INVENTORY_UNAVAILABLE` | JVMs are still warming up (bug-log B32); retry after a few seconds — the scripts warm up automatically |
| Login fails / 401 everywhere | `.env` changed after Keycloak first imported the realm: `make reset && make up` |
| Topics missing after a broker problem | `make topics` |
| `./mvnw verify` is slow or flaky | stop the app containers first (`make down-all`) so tests get the CPU and memory |

Progress: [docs/progress.md](docs/progress.md) · every bug found and fixed: [docs/bug-log.md](docs/bug-log.md)

## Tech
Java 21 · Spring Boot · Spring Cloud Gateway · Spring Kafka · Postgres · Flyway · Redis · Keycloak ·
Resilience4j · OpenTelemetry · Grafana · Testcontainers · k6 · Playwright · Docker Compose · GitHub Actions

Not built yet: a Kubernetes deployment (kind, Helm, Strimzi, CloudNativePG) — Phase 5 in [docs/progress.md](docs/progress.md).
