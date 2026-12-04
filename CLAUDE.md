# CLAUDE.md — QuickCart

You are helping Dheeraj build **QuickCart**, a portfolio-grade quick-commerce platform
(10-minute grocery delivery, like Blinkit / Zepto / Swiggy Instamart) using Java + Spring Boot
microservices, Kafka, Postgres and Redis. The goal is a project that **holds up in an SDE2-level
interview**: every design choice must be explainable, tested, and measured.

## Read before you write code
1. `docs/00-overview.md` — scope, non-goals
2. `docs/01-architecture.md` — services, flows, ports
3. `docs/02-conventions.md` — code style, package layout, error handling (FOLLOW STRICTLY)
4. `docs/03-events.md` — Kafka topics, envelope, every event/command payload (the contract)
5. `docs/04-order-saga.md` — saga state machine, timeouts, compensations
6. The spec of the service you are touching: `docs/services/<service>.md`
7. `docs/progress.md` — what is done; continue from the first unchecked item

If a doc and the code disagree, **stop and ask** which one is right. Do not silently diverge.
If you make a design change, update the relevant doc and add an ADR in `docs/adr/`.

## Repo layout
```
quickcart/
├── CLAUDE.md
├── pom.xml                      # Maven parent (multi-module)
├── libs/
│   ├── event-contracts/         # Java records for every event/command + EventEnvelope
│   └── messaging-support/       # Outbox (entity, relay), idempotent-consumer helper, Kafka config
├── services/
│   ├── gateway/                 # Spring Cloud Gateway, JWT, rate limiting      :8080
│   ├── order-service/           # Orders + saga orchestrator                    :8081
│   ├── inventory-service/       # Stores, catalog, stock, reservations          :8082
│   ├── payment-service/         # Payments, ledger, PSP integration, recon      :8083
│   ├── dispatch-service/        # Riders, assignment, pickup/delivery           :8084
│   └── tracking-service/        # SSE live tracking, notifications, demo UI     :8085
├── tools/
│   ├── mock-psp/                # Fake payment gateway with failure injection   :8090
│   └── rider-simulator/         # Simulated riders: GPS pings, accept offers    :8091
├── infra/                       # docker-compose, postgres init, keycloak realm, k8s, grafana
├── load-tests/                  # k6 scripts
├── docs/                        # design docs, ADRs, progress tracker
└── interview-notes/             # PRIVATE — gitignored, never commit
```

## Tech baseline
- Java 21 (LTS). Spring Boot: latest stable GA — **check start.spring.io before generating the parent POM**
  and pick a matching Spring Cloud release train. Do not guess versions.
- Maven multi-module. Flyway for migrations. Spring Data JPA (+ JdbcTemplate for hot paths).
- Kafka via Spring for Apache Kafka. JSON events (Jackson). Postgres 16. Redis 7.
- Resilience4j, Micrometer, OpenTelemetry Java agent, Testcontainers, JUnit 5, AssertJ.
- No Lombok — use Java records and plain classes.

## Commands
```bash
make up            # docker compose up infra (kafka, postgres, redis, keycloak, kafka-ui, lgtm)
make down
./mvnw -q verify   # build + all tests (Testcontainers needs Docker running)
./mvnw -pl services/order-service spring-boot:run
make topics        # (re)create Kafka topics
k6 run load-tests/flash-sale.js
```
If a Makefile target doesn't exist yet, create it.

## Non-negotiable rules
- **Money is `long` minor units (paise) + ISO currency.** Never `double`/`float`.
- **Every state change that emits an event uses the transactional outbox.** Never call
  `kafkaTemplate.send()` inside business logic.
- **Every Kafka consumer is idempotent** (processed_events table, same DB transaction).
- **Kafka message key = orderId** for all order-related topics (riderId for `rider.locations`).
- Event/command records live ONLY in `libs/event-contracts`. Services never define their own copies.
- One database per service (separate DBs in one Postgres container locally). No cross-service DB access.
- REST errors use RFC 9457 `ProblemDetail`.
- Each task ends with: tests passing (`./mvnw -q verify`), `docs/progress.md` updated, a short
  summary of what changed and anything I should know for interviews.
- Write tests alongside code: unit tests for domain logic, Testcontainers integration tests for
  repositories/consumers/outbox. A feature without a test is not done.
- Keep changes scoped to the current task. Don't refactor unrelated code without asking.
- Never write to or commit `interview-notes/`. Never commit secrets; use `.env` (gitignored) + `.env.example`.

## Commit style
Conventional commits: `feat(order): add saga timeout scanner`, `test(inventory): concurrent reservation IT`.
Small commits, one logical change each.
