# ADR-0004: Atomic conditional UPDATE for stock reservation
Status: Accepted

## Context
Flash sales put thousands of concurrent reservations on one row (`FLASH-001`). Overselling is unacceptable.

## Options
1. Optimistic locking (`version` column) — correct, but under contention most transactions fail and retry → retry storms, poor tail latency.
2. `SELECT ... FOR UPDATE` then check then update — correct, two round-trips while holding the lock.
3. **Single conditional UPDATE** `... set reserved = reserved + q where on_hand - reserved >= q` — the row lock
   and predicate re-check happen atomically in one statement (Postgres re-evaluates the WHERE on the latest row version under READ COMMITTED).
4. Redis atomic decrement (Lua) in front of DB — fastest, but two sources of truth and reconciliation complexity.

## Decision
Option 3, with items sorted by SKU to avoid deadlocks; DB CHECK constraints as a safety net.

## Consequences
+ Zero oversell under READ COMMITTED, one round-trip per item, no retries.
- The hot row serializes writers → throughput bounded by single-row lock hold time; measured in load tests.
- Future: if a single SKU needs more throughput, shard stock into N buckets or move hot SKUs to Redis (Option 4).
