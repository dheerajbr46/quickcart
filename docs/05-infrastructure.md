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

## Kubernetes (Phase 5, optional but strong for resume)
- `kind` cluster, one Helm umbrella chart `infra/helm/quickcart` with a subchart per service
  (Deployment, Service, ConfigMap, HPA on CPU, PodDisruptionBudget, readiness/liveness probes).
- Kafka on k8s via **Strimzi** operator; Postgres via **CloudNativePG**; Redis via a simple StatefulSet.
- Ingress-NGINX in front of gateway.
- GitHub Actions: build + test on PR; build images + push to GHCR on main; optional `kind` smoke test job.

## CI (GitHub Actions) — from Phase 0
`.github/workflows/ci.yml`: JDK 21 (temurin), Maven cache, `./mvnw -B verify` (Testcontainers works on ubuntu runners),
upload test reports. Add a badge to README.
