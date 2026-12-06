# Results (task 4.4) — measured on a laptop, reported as measured

## Machine
Apple M1 Pro (8 cores), 16 GB. Docker Desktop VM: 8 CPUs, 7.75 GiB, 1 GiB swap. Everything on one box: 14 containers
(8 apps at `mem_limit 768m`, Kafka, Postgres, Redis, Keycloak, Grafana/Tempo/Loki/Prometheus), the OpenTelemetry agent
on every JVM with **100 % trace sampling** (10 % from the ADR-0020 section on), and k6 on the host. Numbers are for this setup, not a capacity claim.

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

## Steady state — `load-tests/steady-state.sh`
Before and after tuning the order → inventory circuit breaker (count window of 20 calls → 10 s time window, ≥ 20
calls; see "Why it stopped there"). 45 s per rate.

| Arrival rate | Accepted before | POST p95 before | **Accepted after** | **POST p50 / p95 / p99 after** |
|---|---|---|---|---|
| 10/s | 451 / 451 | 1.98 s | **451 / 451 (100 %)** | 79 ms / 0.80 s / 1.61 s |
| 15/s | 578 / 676 (85 %) | 1.32 s | **669 / 675 (99.1 %)** | 230 ms / 1.25 s / 2.28 s |
| 20/s | 395 / 901 (44 %) | 1.86 s | **899 / 900 (99.9 %)** | 297 ms / 0.78 s / 1.22 s |

Placed → CONFIRMED over all 2,019 accepted orders (server clock): p50 1.4 s, p95 7.4 s, p99 9.1 s.
**Sustainable on this box: ≥ 20 orders/s accepted** (was ~10). POST meets the docs/06 target (p95 < 2 s); the
asynchronous placed → CONFIRMED p95 does not — that's CPU-bound saga processing on one shared VM.

## Why it stopped there (evidence, not guesses)
- **CPU starvation:** gateway thread dump mid-burst — all 8 event loops RUNNABLE on ordinary work (RSA JWT checks,
  OTel instrumentation), each getting ~0.35 s CPU per 5.4 s wall (B38). JWT is verified 3× per order (edge +
  defense in depth), every span exported.
- **Memory:** VM at 7.0 / 7.75 GiB with swap full; the OOM killer took Kafka and Tempo (B38).
- **Fail-fast amplification (fixed):** order → inventory `/prices` has a 500 ms budget and 3 retries; the breaker's
  20-call window was < 1 s of traffic at 20/s with every retry counted, so under contention a few slow calls opened it
  and each 5 s open period rejected ~100 orders with 503 `INVENTORY_UNAVAILABLE`. A 10 s time window (≥ 20 calls)
  opens only when inventory is really failing: 20/s went from 44 % to 99.9 % accepted.

## Latency and capacity (ADR-0019 + ADR-0020)
Wake the outbox relay on commit (ADR-0019) and keep 10 % of traces (ADR-0020). Same images, switched by
`WAKE_ON_COMMIT` / `OTEL_SAMPLE_RATIO`; steady state 1 → 10 → 20 → 30 orders/s, 45 s each; **Docker Desktop restarted
before every run** and runs ordered baseline / new / new / baseline, so drift cancels (raw output:
[demo/perf-abba.txt](demo/perf-abba.txt)).

| | Baseline (2 runs) | Both changes (2 runs) |
|---|---|---|
| 1/s placed → CONFIRMED p50 | 463 / 465 ms | 288 / 257 ms (200 ms of it is the mock PSP's webhook delay) |
| 1/s placed → STOCK_RESERVED p50 | 97 / 119 ms | 25 / 19 ms |
| 10/s placed → CONFIRMED p50 / p95 | 464 / 824 ms · 1.1 / 3.0 s | 262 / 234 ms · 0.9 / 0.3 s |
| 20/s accepted | 85 % / 36 % | 99.6 % / 99.9 % |
| 20/s POST p95 | 2.3 / 6.0 s | 0.59 / 0.74 s |
| 20/s placed → CONFIRMED p50 / p95 | 2.1 / 0.9 s · 4.9 / 5.5 s | 0.27 / 0.27 s · 1.8 / 1.4 s |
| 30/s accepted | 15 % / 31 % | 96 % / 70 % |
| lgtm CPU (avg) · all containers | 118 / 97 % · 528 / 504 % | 52 / 36 % · 485 / 392 % (for 2–4× more orders) |

Reading it honestly: at idle the gain is ADR-0019 (CPU is not the limit at 1/s; our own share of placed → CONFIRMED
went from ~265 ms to ~70 ms). Under load most of the gain is capacity freed by ADR-0020 (the baseline VM ended each
run with swap full and load average ~40). The two were not separated under load: those runs coincided with host
swapping (bug-log B44) and were discarded. It is not "20× faster": ~1.7× end-to-end at idle (bounded by the simulated
PSP), 3–8× on latency at 20/s, and the box now sustains 20/s cleanly where the baseline failed.

## What I would change next
1. ~~Breaker: time-based window~~ — done (table above).
2. ~~Sample traces at 10 % under load~~ — done with wake-on-commit (next section).
3. Give Docker ≥ 12 GB, or run load tests against Kubernetes with separate nodes (Phase 5).
4. Verify JWT once at the edge for internal hops (trade-off: defense in depth; ADR-0012).

## Chaos — `load-tests/chaos/run.sh` (3 orders/s for 60 s, fault, wait until every order is terminal and every outbox drained, then `check-invariants`)
| # | Fault | Outcome of the run's orders | Invariants | Settled |
|---|---|---|---|---|
| C1 | payment-service killed 60 s | 62 delivered, 119 cancelled `PAYMENT_TIMEOUT` (voided/released) | hold, ledger balanced | 470 s (riders were the queue afterwards) |
| C2 | PSP: 30 % timeouts, 10 % errors, 0.2–1.5 s latency | 53 delivered, 115 `PAYMENT_PSP_UNAVAILABLE` (breaker open → fast fail), 1 `PAYMENT_TIMEOUT` | hold, no double charge | 80 s after chaos off |
| C3 | 50 % duplicate webhooks + payment-service restarted mid-batch | 165 delivered, 16 `PAYMENT_TIMEOUT` (payment down 43 s vs 45 s step timeout: by design) | hold; 0 payments with duplicate journal entries | 380 s |
| C4 | Postgres frozen 3 × 8 s | 60 delivered, 0 cancelled | hold | 80 s |
| C5 | 2 order-service instances, one `docker kill`ed | before ADR-0017: 120 delivered, 57 `STOCK_TIMEOUT`; **after: 181 / 181 delivered** | hold | 400 s |
| C6 | PSP drops 50 % of settlement lines | 467 matched, 603 `MISSING_IN_PSP` (133 before chaos: captures from before mock-psp's last restart — it keeps state in memory) | hold | — |

Findings: **no invariant broke in any run** (no oversell, reservations = orders, ledger balanced, captured ⇔
delivered).
- **C5 (fixed, B41 / ADR-0017):** a hard-killed consumer's partitions sat idle for Kafka's 45 s default session
  timeout while the saga's 10 s stock timeout fired, cancelling orders inventory had already reserved. Now: 10 s
  session timeout (3 s heartbeat) in the shared consumer defaults, 20 s stock timeout → no cancellations on re-run.
- **C3:** the `PAYMENT_TIMEOUT`s are orders that waited longer than the 45 s step timeout while payment-service was
  down (43 s incl. JVM start) — the saga gives up and compensates, as designed.
- **C1/C3:** with 20 simulated riders, recovery is rider-bound: orders queue for a rider after the fault clears.

## Bugs the load tests found
B36 retried rider actions stranded orders · B37 implicit gateway bulkhead opened the breaker · B38 OOM-killed Kafka
without a volume · B39 compensation raced a pickup (delivered then refunded) · B40 stale pooled connections → 500 ·
B41 failover gap > saga step timeout · B42 SSE streams held up shutdown 30 s.
Details in [bug-log.md](bug-log.md).

## Screenshots
Dashboard: [images/dashboard.png](images/dashboard.png) · one trace across 7 services: [images/trace-order.png](images/trace-order.png)
