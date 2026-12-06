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
Runner: `load-tests/chaos/run.sh C1..C6|all` (3 orders/s for 60 s, fault, settle, `check-invariants`); results in `docs/results.md`, transcripts in `docs/demo/`.

| C1 | Kill payment-service during steady load | `docker kill` for 60s, restart | Orders wait, then saga timeouts cancel (void + release) OR complete after restart; zero stuck orders after 5 min |
| C2 | PSP slow / failing | `POST mock-psp/admin/chaos {timeoutRate:0.3}` | Circuit breaker opens, AUTH_UNKNOWN resolved by poller, no double charge |
| C3 | Duplicate webhooks + Kafka redelivery | `duplicateWebhookRate: 0.5`; restart a consumer mid-batch | No duplicate ledger entries; ledger balanced |
| C4 | Postgres stalls | `docker pause` Postgres 3 × 8 s under load (as run; toxiproxy is not in the stack — a pause is the harsher case: every service's DB stops at once) | Throughput drops, no oversell, no errors beyond timeouts |
| C5 | Kill order-service with 2 instances running | kill one | Other instance takes over partitions + timeout scanning |
| C6 | Recon | `dropSettlementRate: 0.5` (as run; 0.02 of a few hundred captures can drop none) | Recon report flags missing_in_psp entries |

Invariant checker `load-tests/check-invariants.sql` (run after every scenario):
- no order in non-terminal state older than its max deadline
- every CANCELLED order: reservation RELEASED/EXPIRED and payment VOIDED/AUTH_FAILED/none
- every DELIVERED order: payment CAPTURED, reservation COMMITTED
- ledger: Σ debits = Σ credits
(Cross-DB: run per DB and join in a small script, or use a tiny Java/JBang checker.)

### Implementation (task 2.7) — `make check-invariants`, `make test-invariants`
- `load-tests/check-invariants.sh` copies a small snapshot from each service database into a throwaway database
  (`invariants_check`, dropped afterwards) and runs `load-tests/check-invariants.sql` there; exit 0 = all hold,
  1 = violations listed, 2 = could not run. It connects as the Postgres superuser via the container: an operator
  tool, so database-per-service isolation for service users is unchanged.
- Invariants local to one service run inside that database as one statement (one consistent snapshot):
  `load-tests/invariants/local-<service>.sql`. Cross-service invariants join the snapshot and ignore anything
  changed within `GRACE` seconds (default 60), because the four copies are taken at slightly different moments
  and events between services are in flight.
- Checks: stuck orders (saga deadline passed + grace; no deadline in PENDING/STOCK_RESERVED/CONFIRMED; CANCELLING >
  `CANCELLING_MAX`; RIDER_ASSIGNED/PICKED_UP over the alert-only limits); CANCELLED → reservation RELEASED/EXPIRED,
  payment VOIDED/AUTH_FAILED, assignment CANCELLED/FAILED (or none); DELIVERED → CAPTURED, COMMITTED, DELIVERED;
  captured without pickup; exactly one journal entry per capture and none otherwise. Local: unbalanced journal,
  journal without lines, payment unresolved past the resolver window, `reserved` ≠ quantity held by reservations,
  oversold (`reserved > on_hand`, also a DB constraint), expired holds, busy rider without a matching open
  assignment and vice versa, offers/searches the dispatch jobs should have handled, outbox backlog in every DB.
- `--selftest`: (1) a fixture with one good and one bad case per cross-service check, compared with
  `invariants/selftest-expected.txt` (14 violations, no others); (2) each local check against the real databases
  inside a transaction that corrupts one row and is rolled back.
- First real run (2026-12-05, after smoke runs and PSP chaos runs): 12 orders, ledger 74299 = 74299, one violation:
  a CAPTURED payment with no order — left by the task-1.7 manual check that sent commands straight to Kafka (B27).
