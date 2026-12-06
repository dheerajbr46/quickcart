# Results (task 4.4) — measured on a laptop, reported as measured

## Machine
Apple M1 Pro (8 cores), 16 GB. Docker Desktop VM: 8 CPUs, 7.75 GiB, 1 GiB swap. Everything on one box: 14 containers
(8 apps at `mem_limit 768m`, Kafka, Postgres, Redis, Keycloak, Grafana/Tempo/Loki/Prometheus), the OpenTelemetry agent
on every JVM with **100 % trace sampling**, and k6 on the host. Numbers are for this setup, not a capacity claim.

## Flash sale — `load-tests/flash-sale.sh` (the correctness headline)
100 units of FLASH-001; every buyer orders 1. Buyers behave like the app: 429/503/504 are retried after
`Retry-After` with the **same Idempotency-Key**, up to 60 s. Verdict from the databases, not from HTTP answers.

| Run | Buyers / ramp | Orders accepted | Units taken | Oversold | Outcome |
|---|---|---|---|---|---|
| 2,000 / 10 s | 200 arrivals/s | 112 | **100** | **0** | 100 confirmed, 12 cancelled `STOCK_UNAVAILABLE` by the saga |
| 1,000 / 30 s | 33 arrivals/s | 74 | **74** | **0** | most buyers got no definite answer within 60 s (overload) |
| (every other run, incl. broken ones) | | n | n | **0** | units taken = live reservations = accepted (≤ 100) |

Zero oversell held in every run, including runs where Kafka was killed (B38). What did **not** hold: the latency
SLO at these arrival rates — the edge sheds load (503 + Retry-After) and many buyers ran out of their 60 s.
Time from PENDING to the reservation outcome (2,000-buyer run): p50 1.0 s, p95 10.8 s.

## Steady state — `load-tests/steady-state.sh` (RATES=5,10,15,20, 45 s each)
| Arrival rate | Accepted (202) | POST /orders p50 / p95 / p99 |
|---|---|---|
| 5/s | 185 / 224 (83 %, first stage: warm-up tail) | 76 ms / 1.94 s / 3.76 s |
| **10/s** | **451 / 451 (100 %)** | 105 ms / 1.98 s / 3.39 s |
| 15/s | 578 / 676 (85 %) | 331 ms / 1.32 s / 1.75 s |
| 20/s | 395 / 901 (44 %) | 504 ms / 1.86 s / 2.63 s |

Placed → CONFIRMED over all 1,609 accepted orders (server clock): p50 1.08 s, p95 6.9 s, p99 9.6 s.
**Sustainable on this box: ~10 orders/s.** The docs/06 target (p95 < 2 s) is met for POST latency at 10–20/s but
not for placed → CONFIRMED.

## Why it stops there (evidence, not guesses)
- **CPU starvation:** gateway thread dump mid-burst — all 8 event loops RUNNABLE on ordinary work (RSA JWT checks,
  OTel instrumentation), each getting ~0.35 s CPU per 5.4 s wall (B38). JWT is verified 3× per order (edge +
  defense in depth), every span exported.
- **Memory:** VM at 7.0 / 7.75 GiB with swap full; the OOM killer took Kafka and Tempo (B38).
- **Fail-fast amplification:** order → inventory `/prices` has a 500 ms budget, 3 retries, and a 20-call breaker
  window (≈ 1 s of traffic at 20/s). Under contention a few slow calls open it and each 5 s open period rejects
  ~100 orders with 503 `INVENTORY_UNAVAILABLE` — designed fail-fast, tuned too tight for this box.

## What I would change next (not done; each needs its own measurement)
1. Breaker: time-based window (10 s, min 20 calls) and count a retried request once.
2. Sample traces at 10 % under load (`OTEL_TRACES_SAMPLER=parentbased_traceidratio`).
3. Give Docker ≥ 12 GB, or run load tests against Kubernetes with separate nodes (Phase 5).
4. Verify JWT once at the edge for internal hops (trade-off: defense in depth; ADR-0012).

## Chaos — `load-tests/chaos/run.sh` (3 orders/s for 60 s, fault, wait until every order is terminal and every outbox drained, then `check-invariants`)
| # | Fault | Outcome of the run's orders | Invariants | Settled |
|---|---|---|---|---|
| C1 | payment-service killed 60 s | 62 delivered, 119 cancelled `PAYMENT_TIMEOUT` (voided/released) | hold, ledger balanced | 470 s (riders were the queue afterwards) |
| C2 | PSP: 30 % timeouts, 10 % errors, 0.2–1.5 s latency | 53 delivered, 115 `PAYMENT_PSP_UNAVAILABLE` (breaker open → fast fail), 1 `PAYMENT_TIMEOUT` | hold, no double charge | 80 s after chaos off |
| C3 | 50 % duplicate webhooks + payment-service restarted mid-batch | 172 delivered, 9 `PAYMENT_TIMEOUT` | hold; 0 payments with duplicate journal entries | 290 s |
| C4 | Postgres frozen 3 × 8 s | 60 delivered, 0 cancelled | hold | 80 s |
| C5 | 2 order-service instances, one `docker kill`ed | 120 delivered, 57 `STOCK_TIMEOUT` | hold | 250 s |
| C6 | PSP drops 50 % of settlement lines | 467 matched, 603 `MISSING_IN_PSP` (133 before chaos: captures from before mock-psp's last restart — it keeps state in memory) | hold | — |

Findings: **no invariant broke in any run** (no oversell, reservations = orders, ledger balanced, captured ⇔
delivered). Two things worth tuning, not done:
- **C5:** a hard-killed consumer's partitions sit idle until Kafka's session timeout; the saga's 10 s stock timeout
  fires first, so 57 orders were cancelled although inventory had answered (late replies released — same mechanism
  as B33). Fix options: saga step timeouts > session timeout, or a shorter session timeout (heartbeat ≤ ⅓).
- **C1/C3:** with 20 simulated riders, recovery is rider-bound: orders queue for a rider after the fault clears.

## Bugs the load tests found
B36 retried rider actions stranded orders · B37 implicit gateway bulkhead opened the breaker · B38 OOM-killed Kafka
without a volume · B39 compensation raced a pickup (delivered then refunded) · B40 stale pooled connections → 500.
Details in [bug-log.md](bug-log.md).

## Screenshots
Dashboard: [images/dashboard.png](images/dashboard.png) · one trace across 7 services: [images/trace-order.png](images/trace-order.png)
