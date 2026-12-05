# 02 — Code Conventions

## Package layout (per service) — package by feature, hexagonal-lite
```
com.quickcart.order
├── OrderServiceApplication.java
├── api/            # @RestController, request/response DTOs (records), exception handler
├── domain/         # Entities, value objects, state machine, domain exceptions — no Spring imports where avoidable
├── application/    # Use-case services (@Service, @Transactional), saga orchestrator
├── messaging/      # Kafka listeners (thin: deserialize → call application layer)
├── persistence/    # Spring Data repositories, JdbcTemplate queries
└── config/         # @Configuration classes, properties records (@ConfigurationProperties)
```
Shared code goes in `libs/`, never copy-pasted between services.

## Java style
- Records for DTOs, events, commands, value objects (`Money`, `GeoPoint`, `Sku`).
- Constructor injection only. No field injection. No Lombok.
- `Optional` only as return type. No nulls in collections.
- Use `java.time.Instant` (UTC) everywhere; DB columns `timestamptz`.
- IDs: UUIDv7 (time-ordered) generated in the app — add a small `Ids.newId()` util in `messaging-support`.
- Money: `record Money(long amountMinor, String currency)`; never floating point.
- Enums for states; transitions validated in the domain (`order.transitionTo(...)` throws on illegal move).

## REST
- Base path `/api/...` at the gateway; services expose without `/api` prefix and gateway rewrites.
- Errors: RFC 9457 `ProblemDetail` via a `@RestControllerAdvice` per service. Include `code` property
  (e.g. `OUT_OF_STOCK`, `ORDER_NOT_FOUND`).
- `POST /orders` requires `Idempotency-Key` header; same key + same body → same response.
- Validation with Jakarta Bean Validation on request records.
- OpenAPI via springdoc; Swagger UI enabled in local profile.

## Persistence
- Flyway migrations in `src/main/resources/db/migration`, `V1__init.sql`, `V2__...`. Never edit an applied migration.
- Every table: `created_at timestamptz not null default now()`, and `updated_at` where rows change.
- Mutable aggregates use `version bigint` for optimistic locking unless a doc says otherwise.
- Hot paths (stock reservation, rider assignment) use explicit SQL via JdbcTemplate.

## Messaging
- Producers: write to `outbox` table in the same transaction as the state change. Relay publishes.
- Consumers: `@KafkaListener` → `IdempotentHandler.handle(envelope, () -> ...)` which inserts
  `event_id` into `processed_events` and runs the handler in ONE transaction; duplicate → skip.
- Consumer error handling: `DefaultErrorHandler` with exponential backoff (3 attempts), then publish
  to `<topic>.DLT`. Non-retryable exceptions (deserialization, validation) go straight to DLT.
  Inspect / replay / discard through the owning service's `/admin/dlt` (ADR-0011); never re-produce by hand.
  Because a replay can arrive after newer messages for the same key, handlers must keep treating out-of-date
  messages as stale, not as errors.
- Producer config: `acks=all`, `enable.idempotence=true`.
- Consumer config: `enable.auto.commit=false`, `isolation.level=read_committed`, manual ack via container.
- Consumer group id = `<service-name>`.

## Logging & observability
- Structured JSON logs (Spring Boot structured logging, ECS or logstash format).
- Always log `orderId` and `correlationId` via MDC in listeners and controllers.
- Custom metrics with Micrometer, names `quickcart.<area>.<metric>` (e.g. `quickcart.saga.duration`).
- Run with the OpenTelemetry Java agent (see `05-infrastructure.md`); propagate trace context in Kafka headers.

## Testing
- Unit: domain + state machine, no Spring context. Fast.
- Integration: `@SpringBootTest` + Testcontainers (Postgres, Kafka, Redis) using `@ServiceConnection`.
  Use a shared singleton container base class per service to keep the suite fast.
- Awaitility for async assertions. Never `Thread.sleep` in tests.
- Name tests by behavior: `reserveStock_whenConcurrentRequestsExceedStock_neverOversells()`.

## Config
- `application.yml` + `application-local.yml` + `application-docker.yml`. Secrets from env vars.
- Typed config via `@ConfigurationProperties` records, e.g. `SagaProperties(Duration paymentTimeout, ...)`.
