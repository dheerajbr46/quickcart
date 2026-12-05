# ADR-0011: Dead letters are inspected and replayed through an admin endpoint in every service
Status: Accepted (task 2.6; option chosen by Dheeraj on 2026-12-05)

## Context
A message that still fails after 3 attempts, or cannot be deserialized, goes to `<topic>.DLT` (docs/02-conventions.md).
Until now nothing read those topics. A dead letter is a stuck saga step: an order that will time out or a
compensation that never ran. Operators need to see why it failed, fix the cause, and then either replay it or
consciously drop it, with a record of which they did.

## Options
1. **Kafka UI only** + runbook. No code. Replaying by hand means retyping key, value and headers; easy to get the key
   wrong (wrong partition, broken per-order ordering), no audit, nothing testable.
2. **Replay CLI** (`tools/dlt-replay`). No service changes, but a separate tool that needs broker credentials, has no
   view of which consumer group failed, keeps no audit next to the data, and is tested apart from the services.
3. **Admin endpoint in every consuming service**, implemented once in messaging-support. The service knows its own
   listener topics and consumer groups, owns a database for the audit trail, and is already deployed and monitored.

## Decision
Option 3. messaging-support auto-configures, in every service that consumes Kafka and has a database:
- `GET /admin/dlt[?status=PENDING|REPLAYED|DISCARDED]` — the service's dead-letter topics (derived from its own
  `@KafkaListener` topics) and their records: DLT position, key, original topic/partition/offset, consumer group,
  exception class and message (from Spring's `kafka_dlt-*` headers), eventId/eventType when the value is an
  envelope, and status. Records failed by **another** consumer group on a shared topic are not shown.
- `POST /admin/dlt/{topic}/{partition}/{offset}/replay` — sends the original bytes, key and headers (minus
  `kafka_dlt-*`, plus `quickcart_replayed_from`) to the original topic. Same key → same partition → per-order order
  kept. 409 `ALREADY_HANDLED` if replayed or discarded before.
- `POST …/discard {"reason": …}` — reason required; for messages that must not run (e.g. the order was settled by
  hand).
- `POST /admin/dlt/{topic}/replay-pending` — replays every PENDING record of a topic, oldest first (after a fix).
- Audit: table `dead_letter_action` (library migration `V0_2`), one row per handled record. Status = row or PENDING.
- Metric `quickcart.dlt.published{topic}` counts every dead-lettering (alert on any increase);
  `quickcart.dlt.replayed{topic}`, `quickcart.dlt.discarded{topic}`.

**Send, then record.** Recording first and then failing to send would mark a message replayed that never was.
Sending first means a crash in between, or two operators clicking at once, can send it twice; consumers dedupe on
eventId (`processed_events`), so the second copy is a no-op. Tested: two concurrent replays → applied once, one audit row.

**Reading** uses a short-lived consumer with `assign()` (no group, no commits, `allow.auto.create.topics=false`), from
the beginning to the end offset. DLTs are small by design; a large one is an incident, not a paging problem.

**Flyway:** library migrations (`db/messaging`, `V0_x`) now arrive after services' own `V1…`, so services set
`spring.flyway.out-of-order: true`. Library and service migrations never depend on each other's tables.

## Consequences
+ One implementation and one IT for every service; an operator sees why it failed before deciding.
+ A replay that fails again dead-letters again, with `replayedFrom` pointing at the original: nothing is lost.
- Replay can deliver an old message after newer ones for the same order. That's safe here because saga replies
  that no longer fit are STALE (saga rule 3) and commands are idempotent, but it is a property every consumer must keep.
- Replay re-delivers to every consumer group of the source topic; the others skip it by eventId.
- Unauthenticated until Phase 3 (`ops` role); the gateway does not route `/admin`.
