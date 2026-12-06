# ADR-0019: Wake the outbox relay when a transaction commits

**Status:** accepted (2026-12-06) · **Measured by:** `load-tests/steady-state.sh`, baseline/both/both/baseline ([results](../results.md#latency-and-capacity-adr-0019--adr-0020))

## Context
Every saga hop goes through an outbox: commit → the relay polls (every 100 ms, 2 threads) → Kafka → consumer → commit →
the next relay poll. Placed → CONFIRMED crosses four outboxes, so at idle about a quarter of our own time was spent
waiting for polls: the stock hop (placed → STOCK_RESERVED) had a p50 of ~110 ms for two outbox hops of real work
that takes a few ms.

## Decision
`OutboxWriter.append` registers an `afterCommit` callback that calls `OutboxScheduler.wakeUp(bucket)`: one relay pass
for **that bucket only**, on the relay's own executor, as soon as the row is durable. Polling stays, as the fallback.
- **The relay remains the only publisher.** Sending from the committing thread would race the relay (duplicates)
  and bypass the per-bucket advisory lock (per-order ordering). A wake-up is just an earlier relay pass.
- **Coalescing:** at most one queued pass per bucket; the flag is cleared when the pass starts, so a row committed
  during a pass gets a pass of its own. If another relay holds the bucket's lock, the pass does nothing and that relay
  or the next poll sends the row (≤ 100 ms, as before).
- **No trace context:** the pass is submitted under `Context.root()`. Otherwise the OpenTelemetry agent carries the
  committing request's trace into the executor and every SQL statement and send of the pass becomes spans of an
  unrelated order (bug-log B43).
- Never on rollback (`afterCommit`); switch: `quickcart.messaging.relay.wake-on-commit` (compose: `WAKE_ON_COMMIT`).

## Consequences
- Idle (1 order/s): stock hop p50 97–119 ms → 19–25 ms; placed → CONFIRMED p50 ~465 → ~270 ms, of which 200 ms is
  the mock PSP's simulated webhook delay — our own share fell from ~265 ms to ~70 ms.
- Under load it is measured together with ADR-0020 (see results); runs where it was measured alone were invalidated
  by host memory pressure, so its separate share under load is not claimed.
- One extra small transaction per committing transaction; passes that lose the lock return immediately.
- Rejected: Postgres `LISTEN/NOTIFY` (cross-instance wake-ups — a real gain only with several relay instances, at
  the cost of a dedicated connection per instance); a shorter poll interval (pays the cost when idle, still waits).
- Tests: `OutboxIT` (callback after commit, never on rollback; a row is published within 3 s with a one-hour poll
  interval), `OutboxSchedulerTest` (only the woken bucket is drained; wake-ups while stopped are ignored).
