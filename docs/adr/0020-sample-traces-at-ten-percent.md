# ADR-0020: Keep 10 % of traces, decided at the edge

**Status:** accepted (2026-12-06) · **Measured by:** `load-tests/steady-state.sh` ([results](../results.md#latency-and-capacity-adr-0019--adr-0020))

## Context
Every request was traced (`always_on`). On the laptop the telemetry backend (Grafana LGTM: Tempo, Loki, Prometheus)
was the single biggest CPU user under load (~100–120 %), Tempo grew to ~2 GiB and was OOM-killed on the third
consecutive load run, and the Docker VM's swap filled. Tracing is a debugging tool; at production volume nobody keeps
every trace either.

## Decision
`OTEL_TRACES_SAMPLER=parentbased_traceidratio`, `OTEL_TRACES_SAMPLER_ARG=0.1` for every app (compose and
`infra/run-apps.sh`); `OTEL_SAMPLE_RATIO=1` restores full tracing for a debugging session.
- **Parent-based:** the gateway decides once per request; the decision travels in `traceparent` through HTTP and,
  via the outbox's stored headers, through Kafka. A kept order is kept whole across every service; a dropped one
  leaves no partial traces.
- Logs and metrics are not sampled: every log line still carries its trace id, and Grafana dashboards still count
  every request.

## Consequences
- With ADR-0019, measured baseline / both / both / baseline on a freshly restarted Docker each run: lgtm CPU
  ~110 % → ~45 %; 20 orders/s accepted 36–85 % → 99.6–99.9 %, POST p95 2.3–6.0 s → 0.6–0.7 s; 30/s accepted
  15–31 % → 70–96 %. Total CPU of all containers fell while they processed 2–4× more orders.
- 9 in 10 orders have no trace: to debug one specific order, find it in the logs (trace id present) or rerun with
  `OTEL_SAMPLE_RATIO=1`. Tail-based sampling (keep every error/slow trace) needs an OpenTelemetry Collector —
  the upgrade if this becomes a problem.
- Rejected: turning tracing off under load (loses the cross-service view the project is meant to show).
