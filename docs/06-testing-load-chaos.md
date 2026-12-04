# 06 — Testing, Load & Chaos

## Test pyramid
1. Unit (domain/state machines) — milliseconds, most tests.
2. Integration per service with Testcontainers — repositories, consumers, outbox, Redis, WireMock for HTTP deps.
3. End-to-end (`e2e/` module or `load-tests/smoke.js`) against the compose stack: place order → DELIVERED with rider-simulator running.

## Load tests (k6, `load-tests/`)
Auth: scripts fetch tokens from Keycloak using `quickcart-loadtest` client in `setup()`.

### flash-sale.js — the headline number
- Seed: `FLASH-001` on_hand = 100 at store Gachibowli.
- 2,000–5,000 VUs, each places one order for 1 × FLASH-001 near that store, ramp in 10s.
- After run: query `GET /api/orders?...` or DB → assert CONFIRMED + PENDING-with-reservation ≤ 100,
  inventory `reserved + sold == 100`, never negative. Script prints a summary table.
- Report: total requests, success, rejected `OUT_OF_STOCK`, p95/p99 latency for `POST /orders`, time to all-settled.

### steady-state.js
- Constant arrival rate (e.g. 50 → 200 orders/s step-up), random SKUs/locations, simulator with 200 riders at 50x speed.
- Report max sustainable rate where p95 (order → CONFIRMED) < 2s and no growing consumer lag.

### Results
Record in `docs/results.md`: machine specs, numbers, Grafana screenshots. Be honest — local laptop numbers are fine.

## Chaos scenarios (scripts in `load-tests/chaos/`, record each as a short screen video)
| # | Scenario | How | Expected |
|---|---|---|---|
| C1 | Kill payment-service during steady load | `docker kill` for 60s, restart | Orders wait, then saga timeouts cancel (void + release) OR complete after restart; zero stuck orders after 5 min |
| C2 | PSP slow / failing | `POST mock-psp/admin/chaos {timeoutRate:0.3}` | Circuit breaker opens, AUTH_UNKNOWN resolved by poller, no double charge |
| C3 | Duplicate webhooks + Kafka redelivery | `duplicateWebhookRate: 0.5`; restart a consumer mid-batch | No duplicate ledger entries; ledger balanced |
| C4 | Network latency to Postgres | toxiproxy 300ms latency on inventory DB | Throughput drops, no oversell, no errors beyond timeouts |
| C5 | Kill order-service with 2 instances running | kill one | Other instance takes over partitions + timeout scanning |
| C6 | Recon | `dropSettlementRate: 0.02` | Recon report flags missing_in_psp entries |

Invariant checker `load-tests/check-invariants.sql` (run after every scenario):
- no order in non-terminal state older than its max deadline
- every CANCELLED order: reservation RELEASED/EXPIRED and payment VOIDED/AUTH_FAILED/none
- every DELIVERED order: payment CAPTURED, reservation COMMITTED
- ledger: Σ debits = Σ credits
(Cross-DB: run per DB and join in a small script, or use a tiny Java/JBang checker.)
