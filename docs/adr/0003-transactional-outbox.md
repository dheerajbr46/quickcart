# ADR-0003: Transactional outbox with polling relay
Status: Accepted; relay locking amended by ADR-0007

## Context
Updating the DB and publishing to Kafka are two systems; doing both directly risks "DB committed, event lost"
or "event sent, DB rolled back" (the dual-write problem).

## Options
1. Publish directly after commit — loses events on crash.
2. Kafka transactions — only atomic across Kafka, not Postgres.
3. **Outbox + polling relay** (`FOR UPDATE SKIP LOCKED`).
4. Outbox + CDC (Debezium) — lower latency, no polling, but another moving part (Kafka Connect).

## Decision
Option 3 for simplicity; Debezium documented as the upgrade path.

## Consequences
+ Atomic state change + event intent. Works with multiple relay instances.
- At-least-once publish (crash between send and mark) → consumers must be idempotent (they are).
- Polling adds ~100ms latency and DB load; tune batch size/interval; index on unpublished rows.
