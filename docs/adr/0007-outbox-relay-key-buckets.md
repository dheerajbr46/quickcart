# ADR-0007: Outbox relay partitions work by key bucket, not by row lock
Status: Accepted (amends ADR-0003)

## Context
ADR-0003 chose a polling relay with `select ... order by created_at limit 200 for update skip locked`.
With two or more relays that loses per-key order. Relay A locks rows 1–200, which include
`ReserveStock` for order X; relay B skips them, locks rows 201–400, which include `ReleaseStock`
for the same order, and can publish first. Kafka keeps order only for what it receives in order.

This was observed, not just reasoned about: with that query and no other coordination,
`OutboxRelayConcurrencyIT` failed in 6 of 6 runs, e.g. one key arrived as `…, 9, 14, 15, 10, 16, 11, …`.

A second problem: `created_at` defaults to `now()`, which is constant for a whole transaction,
so rows written together (e.g. `VoidPayment` + `ReleaseStock`) had no defined order.

## Options
1. **Single active relay** — one advisory lock for the whole outbox. Simple; throughput capped at one relay per service.
2. **Key buckets** — `bucket = floorMod(key.hashCode(), N)` stored on the row; a relay works on a bucket only
   while holding `pg_try_advisory_xact_lock(ns, bucket)`. One key → one bucket → one relay at a time.
3. Skip rows whose key has an earlier unpublished row locked by someone else — complex SQL, easy to get wrong.
4. CDC (Debezium) reading the WAL in commit order — no polling, but Kafka Connect to operate.

## Decision
Option 2, with `seq bigint generated always as identity` as the publish order. Default 8 buckets.
Within a bucket a relay sends rows sequentially (`send().get()`), stops at the first failure, and marks
only the rows sent, all in one transaction.

## Consequences
+ Per-key order holds with any number of relays; relays still share load across buckets.
+ The advisory lock is transaction-scoped: a crashed relay's lock is released with its connection.
- Bucket count must be identical on all instances and changed only with an empty outbox
  (existing rows keep their bucket).
- `seq` is assigned at insert, not commit. Two transactions writing the same key concurrently could commit
  out of seq order. Services prevent that already: writes for one aggregate are serialized by its
  optimistic lock (`version`). Code that writes the same key outside an aggregate lock must not rely on order.
- Sequential sends cost one broker round trip per row (the relay's producer uses `linger.ms=0` for this).
  Pipelining sends is the upgrade path if Phase 4 load tests show the relay as a bottleneck.
- At-least-once is unchanged: a crash after a send but before commit republishes those rows.
