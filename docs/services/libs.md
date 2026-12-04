# Shared libraries

## libs/event-contracts
- `EventEnvelope`, all command/event records from `docs/03-events.md`, `EventTypes` registry
  (`Map<String, Class<?>>` + `version`), `Topics` constants.
- `EnvelopeFactory.wrap(payload, aggregateId, correlationId, causationId)` and `payloadOf(envelope)`. The factory is
  constructed with a `JsonMapper`, a `Clock` and an event-id `Supplier<UUID>` (wired to `Ids::newId` from messaging-support).
- No Spring dependency (Jackson 3 databind and annotations only). Unit test: every registered type round-trips through JSON.

## libs/messaging-support (Spring Boot auto-configuration)
### Outbox
```sql
create table outbox (
  id uuid primary key,              -- = eventId
  topic text not null, message_key text not null,
  event_type text not null, payload jsonb not null,   -- full envelope
  headers jsonb,                    -- incl. traceparent captured at write time
  created_at timestamptz not null default now(),
  published_at timestamptz
);
create index outbox_unpublished on outbox(created_at) where published_at is null;
```
- `OutboxWriter.append(topic, key, payload, correlationId, causationId)` — `@Transactional(propagation = MANDATORY)`
  so it fails fast if called outside a transaction.
- `OutboxRelay` — `@Scheduled(fixedDelay = 100ms)`:
  ```sql
  select * from outbox where published_at is null order by created_at limit 200 for update skip locked
  ```
  send each with `kafkaTemplate.send(...).get(timeout)` (preserve per-key order: send sequentially),
  then `update outbox set published_at = now() where id = any(:ids)`. All inside one DB tx.
  Crash after send but before update → duplicate publish → consumers dedupe on eventId (by design).
- Cleanup job: delete published rows older than 3 days.
- Metrics: `quickcart.outbox.lag` (age of oldest unpublished), `quickcart.outbox.published`.
- Trace propagation: capture current `traceparent` into `headers` at append time and restore it as
  Kafka header on send, so traces connect across the async hop.

### Idempotent consumer
```sql
create table processed_events (event_id uuid primary key, processed_at timestamptz not null default now());
```
`IdempotentHandler.handle(EventEnvelope env, Runnable work)`: in one tx: `insert ... on conflict do nothing`;
0 rows → duplicate → return; else run work. Cleanup rows older than 14 days.

### Kafka defaults
Auto-config for producer (`acks=all`, idempotence), consumer (manual ack, read_committed), `DefaultErrorHandler`
with `DeadLetterPublishingRecoverer`, JSON envelope (de)serializer, MDC population (`orderId`, `correlationId`, `eventType`).

### Tests
Testcontainers IT: write 1,000 outbox rows across 50 keys from concurrent threads, run 2 relays concurrently,
assert every event published, per-key order preserved, no row published twice by the relays' bookkeeping.
