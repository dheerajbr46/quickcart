# ADR-0018: Time-based window for the order → inventory circuit breaker

**Status:** accepted (2026-12-06) · **Found by:** steady-state load test (docs/results.md)

## Context
Placing an order calls inventory `/prices` synchronously (500 ms budget, Retry of 3 attempts wrapping the breaker).
The breaker used a 20-call count window, minimum 10 calls. Every retry attempt is a call, so at 20 orders/s the
window held < 1 s of traffic. Under CPU contention a handful of slow responses opened it, and each 5 s open period
rejected ~100 orders with 503 `INVENTORY_UNAVAILABLE` while inventory was healthy: 44 % accepted at 20/s.

## Decision
`TIME_BASED` sliding window of 10 s, `minimum-number-of-calls: 20`, failure threshold 50 %, 5 s open — unchanged
otherwise. The breaker opens when half of at least 20 calls in the last 10 s fail: inventory is down, not slow
for a moment.

## Consequences
- 20/s: 99.9 % accepted, POST p95 0.8 s (was 44 %, 1.9 s).
- When inventory really dies, the breaker opens a little later (≥ 20 calls, i.e. ≤ 1 s at 20/s; up to 10 s at
  very low traffic); until then each call still fails within its 500 ms budget, so callers are not stuck.
- Rejected: counting a retried request once (custom Retry/breaker ordering — more code for the same effect);
  raising the 500 ms budget (hides a slow dependency from the customer instead of shedding).
- Tests: `OrderApiIT` — the breaker opens after 21 failed calls and stays closed after a 12-call burst.
