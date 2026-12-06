# ADR-0017: Saga step timeouts exceed the Kafka failover window

**Status:** accepted (2026-12-06) · **Found by:** chaos C5 (bug-log B41)

## Context
When a consumer process dies without leaving its group (crash, `kill -9`, OOM), Kafka reassigns its partitions only
after `session.timeout.ms` — 45 s by default — plus a rebalance. Replies on those partitions wait that long.
The saga's timeout scanner runs on every order-service instance against the database, so it keeps firing during the
gap. With a 10 s stock timeout, chaos C5 (kill one of two order-service instances) cancelled 57 orders
`STOCK_TIMEOUT` whose `StockReserved` was already in Kafka; the late replies were released (consistent, but the
customer lost the order). C3 (payment-service killed and restarted) showed the same with `PAYMENT_TIMEOUT`.

## Decision
1. Shared consumer default (messaging-support): `session.timeout.ms = 10000`, `heartbeat.interval.ms = 3000`
   (≤ ⅓ of the session, B31), unless a service sets its own. Failover gap ≈ 10 s + rebalance (~3 s).
2. Every saga step timeout is longer than that gap: reserve stock 10 s → **20 s**; authorize payment stays 45 s.
   Rule for new steps: timeout ≥ 2 × session timeout.

## Consequences
- A crash no longer turns in-flight orders into cancellations; worst case the customer waits ~15 s longer.
- If inventory is truly down, the customer learns it after 20 s instead of 10 s (the HTTP path still fails fast:
  `/prices` has its own 500 ms budget and breaker).
- Shorter session timeout ⇒ a JVM paused > 10 s (GC, CPU starvation) is evicted and rejoins: one extra rebalance,
  no correctness impact (idempotent consumers). Heartbeats run on a background thread, so slow listeners are
  governed by `max.poll.interval.ms` (5 min), not by this.
- Rejected: static membership (`group.instance.id`) — helps restarts with the same id, not crashes; KIP-848
  consumer protocol — worth adopting later, same session-timeout trade-off.
