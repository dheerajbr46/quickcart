# Shared libraries

## libs/event-contracts
- `EventEnvelope`, all command/event records from `docs/03-events.md`, `EventTypes` registry
  (`Map<String, Class<?>>` + `version`), `Topics` constants.
- `EnvelopeFactory.wrap(payload, aggregateId, correlationId, causationId)` and `payloadOf(envelope)`. The factory is
  constructed with a `JsonMapper`, a `Clock` and an event-id `Supplier<UUID>` (wired to `Ids::newId` from messaging-support).
- No Spring dependency (Jackson 3 databind and annotations only). Unit test: every registered type round-trips through JSON.

## libs/messaging-support (Spring Boot auto-configuration)
### Outbox
Schema ships as `classpath:db/messaging/V0_1__messaging.sql`; each service sets
`spring.flyway.locations: classpath:db/migration,classpath:db/messaging`.
```sql
create table outbox (
  id uuid primary key,              -- = eventId
  seq bigint generated always as identity,   -- publish order (created_at is equal within a tx)
  topic text not null, message_key text not null,
  bucket smallint not null,         -- floorMod(message_key.hashCode(), buckets)
  event_type text not null, payload jsonb not null,   -- full envelope
  headers jsonb,                    -- W3C traceparent captured at write time
  created_at timestamptz not null default now(),
  published_at timestamptz
);
create index outbox_unpublished on outbox(bucket, seq) where published_at is null;
```
- `OutboxWriter.append(topic, key, payload, correlationId, causationId)` returns the envelope. Requires an
  active transaction (same contract as `propagation = MANDATORY`, checked explicitly so no proxy is needed).
- `OutboxRelay` (ADR-0007), every 100ms on its own threads (no `@EnableScheduling` needed), and for one bucket as
  soon as a transaction that wrote to it commits (`OutboxScheduler.wakeUp`, ADR-0019; polling is the fallback). For each bucket,
  in one DB tx: `pg_try_advisory_xact_lock(ns, bucket)` (skip the bucket if another relay holds it) →
  `select ... where published_at is null and bucket = ? order by seq limit 200` → send each sequentially with
  `send(...).get(timeout)`, stop at the first failure → `update outbox set published_at = now() where id = any(:ids)`.
  Keeps passing while rows remain. Own producer: `acks=all`, idempotence, `linger.ms=0`.
  Crash after send but before commit → duplicate publish → consumers dedupe on eventId (by design).
- Cleanup job (hourly): delete published rows older than 3 days, in batches.
- Metrics: `quickcart.outbox.lag` (age of oldest unpublished, seconds), `quickcart.outbox.published`.
- Trace propagation: capture the current W3C context into `headers` at append time; the relay makes it
  current again before sending, so the OTel agent's producer span joins the original trace.
- Config `quickcart.messaging.*`: `outbox.buckets` (8, same on every instance), `relay.enabled|interval|batch-size|
  send-timeout|threads`, `cleanup.enabled|interval|outbox-retention|processed-events-retention`.

### Idempotent consumer
```sql
create table processed_events (event_id uuid primary key, processed_at timestamptz not null default now());
```
`IdempotentHandler.handle(EventEnvelope env, Runnable work)`: in one tx: `insert ... on conflict do nothing`;
0 rows → duplicate → return; else run work. Cleanup rows older than 14 days
(must exceed Kafka retention, 7 days, or a redelivery could outlive its dedupe row). Concurrent deliveries
of one event are safe: the second insert waits on the first transaction's uncommitted key.

### Kafka defaults
Customizes Boot's factories (so `@ServiceConnection` keeps working): producer `acks=all` + idempotence;
consumer `auto.offset.reset=earliest` (a new group must not skip messages published before it joined; found
in the 1.4 smoke test), `enable.auto.commit=false` (container commits after the listener), `read_committed`, group id =
`spring.application.name` unless set, value = `ErrorHandlingDeserializer` → `EnvelopeDeserializer` (envelope without
eventId/eventType/aggregateId/payload is rejected). `DefaultErrorHandler`: 3 attempts (200ms, 400ms backoff), then
`<topic>.DLT` via `DeadLetterPublishingRecoverer` (partition chosen by Kafka; DLTs have 1 partition). Not retried:
deserialization errors, `UnknownEventTypeException`, Jackson errors. MDC: `eventId`, `eventType`, `correlationId`,
and `orderId` (`riderId` on `rider.locations`). Wire JSON uses a fixed mapper, independent of service Jackson config.
Services without a DataSource (tracking-service) get these defaults but no outbox beans.

### Tests
Testcontainers IT: write 1,000 outbox rows across 50 keys from concurrent threads, run 2 relays concurrently
(each with its own producer), assert every event published, per-key order preserved, no row published twice
by the relays' bookkeeping. The original row-lock design fails this test (ADR-0007).

## web-support (added in 3.2, ADR-0012)
Servlet services' edge concerns, auto-configured (`WebSupportAutoConfiguration`, off in reactive apps):
- `QuickcartSecurity.build(http, rules)` — the shared resource-server chain; services pass only their own rules.
  Health/info/prometheus and ERROR/ASYNC dispatches open, `/admin/**` ops or admin, anything unlisted denied.
- `RealmRoleConverter` (`realm_access.roles` → `ROLE_*`), `Roles` constants, ProblemDetail 401 (`UNAUTHENTICATED` /
  `INVALID_TOKEN`) and 403 (`FORBIDDEN`) with the `WWW-Authenticate` challenge.
- `CorrelationIdFilter` — `X-Correlation-Id` (safe client value or a UUID) into the MDC and the response.
- `quickcart.security.allow-query-token` (default false) — `?access_token=` on GET, for EventSource clients.
- **test-jar:** `TestTokens` (Keycloak-shaped RS256 tokens from a per-JVM key: customer/rider/ops, expired, wrong
  key/issuer/audience) and `TestJwtDecoderAutoConfiguration`, which every service's tests get just by depending on
  the test-jar. Tests: `WebSupportIT` (12), `ProductionDecoderIT` (2).
