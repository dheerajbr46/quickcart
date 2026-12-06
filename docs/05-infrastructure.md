# 05 — Infrastructure

## Local (docker compose) — `infra/docker-compose.yml`
Infra only by default; services run from IDE/Maven. Profile `apps` adds containerized services:
`docker compose --profile apps up`.

Containers: `kafka` (KRaft, single node), `kafka-init` (creates topics), `kafka-ui`, `postgres`
(init script creates `order_db`, `inventory_db`, `payment_db`, `dispatch_db`), `redis`, `keycloak`,
`lgtm` (grafana/otel-lgtm: Grafana + Tempo + Loki + Prometheus/Mimir + OTel collector in one image),
`toxiproxy` (phase 4, chaos).

## Container images for services
- Build with `./mvnw spring-boot:build-image` (Buildpacks) or a multi-stage Dockerfile using a
  JRE 21 base. Prefer Buildpacks (no Dockerfile to maintain); fall back to Dockerfile if needed.
- Attach OpenTelemetry Java agent: `JAVA_TOOL_OPTIONS=-javaagent:/otel/opentelemetry-javaagent.jar`,
  `OTEL_SERVICE_NAME=<service>`, `OTEL_EXPORTER_OTLP_ENDPOINT=http://lgtm:4318`.
- Health: Spring Actuator liveness/readiness probes; compose `healthcheck` on `/actuator/health/readiness`.

## Observability
- **Traces:** OTel agent auto-instruments Spring MVC, RestClient, JDBC, Kafka. Verify one trace spans
  gateway → order → (outbox relay) → Kafka → inventory → Kafka → order. Outbox relay must restore
  the captured `traceparent` (see libs doc) or the trace breaks at the outbox.
- **Metrics:** Micrometer → OTLP (or Prometheus scrape). Dashboard `infra/grafana/quickcart.json` with panels:
  orders/sec by status, saga p50/p95/p99, saga timeouts by step, outbox lag per service, consumer lag per group,
  reservation failures, PSP latency + error rate + circuit breaker state, recon discrepancies.
- **Logs:** JSON to stdout → Loki; link from trace to logs via traceId.

### Implementation (tasks 4.1–4.2)
- `make otel-agent` downloads the OpenTelemetry Java agent (pinned 2.34.0, SHA-1 checked against Maven Central) to
  `otel/` (gitignored). `infra/run-apps.sh` attaches it to every app when present (`OTEL=0` to run without), with
  `OTEL_SERVICE_NAME=<app>`, OTLP/HTTP to `localhost:4318`, 10s metric interval.
- **Traces:** verified on the running stack — one order produces one trace across 7 services (≈93 spans): gateway →
  order (outbox) → Kafka → inventory → order → payment → mock-psp → webhook back into payment → order → dispatch. The
  rider's accept/pickup/deliver are new requests from the simulator, so they start their own traces.
  `OutboxIT` guards the `traceparent` capture/restore. Screenshot: `docs/images/trace-order.png`.
- **Logs:** the agent ships logs to Loki with `trace_id`/`span_id`; Grafana's "Related logs" on a span works.
- **Metrics, two sources:** the agent exports JVM, HTTP server/client, Hikari pool and Kafka client metrics (incl.
  `kafka_consumer_records_lag`); our own `quickcart.*` Micrometer meters go through Micrometer's OTLP registry.
  In Boot 4 that registry is auto-configured only with `spring-boot-opentelemetry` on the classpath (the condition
  needs `OpenTelemetryProperties`), so every app has `micrometer-registry-otlp` + `spring-boot-opentelemetry`
  (runtime). Export is off unless `QUICKCART_OTLP_METRICS=true` (set by run-apps), so tests never push anywhere.
  Checked: adding the module does not duplicate spans or log lines (same trace shape, one Loki line per log).
- Every `quickcart.*` timer publishes histogram buckets (`management.metrics.distribution.percentiles-histogram.quickcart`)
  so Grafana computes p50/p95/p99 across instances. New timer `quickcart.saga.time_to_confirmed` (placed → CONFIRMED,
  the load tests' SLO); `SagaFlowIT` asserts it is recorded once on the happy path and not on a decline.
- **Dashboard** `infra/grafana/quickcart.json` (uid `quickcart`), provisioned into lgtm by
  `infra/grafana/dashboards.yaml`: SLO stats (orders/s, confirmed p95, saga timeouts, outbox lag, unbalanced ledger,
  recon discrepancies); transitions by status; saga latency; timeouts by step; stale/duplicate/late replies; gateway
  POST status codes; reservations by outcome; HTTP p95 per service; outbox lag/throughput; consumer lag per group;
  PSP latency/outcomes; circuit breakers not closed; webhooks; recon by kind; rider offers; open SSE streams;
  notifications. Every query was run against live data before committing (two were wrong and fixed: `rate()` drops
  `__name__`, and the breaker-state gauge has a 0/1 series per state). Screenshot: `docs/images/dashboard.png`.
- Grafana: http://localhost:3000 (anonymous admin in the lgtm image — local only).

## Kubernetes (Phase 5, optional but strong for resume)
- `kind` cluster, one Helm umbrella chart `infra/helm/quickcart` with a subchart per service
  (Deployment, Service, ConfigMap, HPA on CPU, PodDisruptionBudget, readiness/liveness probes).
- Kafka on k8s via **Strimzi** operator; Postgres via **CloudNativePG**; Redis via a simple StatefulSet.
- Ingress-NGINX in front of gateway.
- GitHub Actions: build + test on PR; build images + push to GHCR on main; optional `kind` smoke test job.

## CI (GitHub Actions) — from Phase 0
`.github/workflows/ci.yml`: JDK 21 (temurin), Maven cache, `./mvnw -B verify` (Testcontainers works on ubuntu runners),
upload test reports. Add a badge to README.
