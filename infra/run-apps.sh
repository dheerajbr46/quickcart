#!/usr/bin/env bash
# Runs the happy-path apps as local JVMs against `make up` infra. Logs and pids go to .run/.
#   infra/run-apps.sh start   build jars (no tests), start every app, wait until all are ready
#   infra/run-apps.sh stop
set -euo pipefail
cd "$(dirname "$0")/.."

RUN=.run
# name:module-dir:port
APPS=(
  inventory-service:services/inventory-service:8082
  payment-service:services/payment-service:8083
  dispatch-service:services/dispatch-service:8084
  order-service:services/order-service:8081
  gateway:services/gateway:8080
  tracking-service:services/tracking-service:8085
  mock-psp:tools/mock-psp:8090
  rider-simulator:tools/rider-simulator:8091
)

stop_all() {
  for pidfile in "$RUN"/*.pid; do
    [ -e "$pidfile" ] || continue
    pid=$(cat "$pidfile")
    if kill "$pid" 2>/dev/null; then
      for _ in $(seq 1 30); do kill -0 "$pid" 2>/dev/null || break; sleep 0.5; done
    fi
    rm -f "$pidfile"
  done
}

case "${1:-start}" in
  stop) stop_all; echo "stopped"; exit 0 ;;
  start) ;;
  *) echo "usage: $0 start|stop" >&2; exit 2 ;;
esac

[ -f .env ] || cp .env.example .env
set -a; . ./.env; set +a          # PSP_WEBHOOK_SECRET (payment, mock-psp), Keycloak secrets (rider-simulator)
mkdir -p "$RUN"
stop_all

# OpenTelemetry agent (make otel-agent) → lgtm on :4318. On by default when the jar is there; OTEL=0 disables.
if [ "${OTEL:-1}" = 1 ] && [ -f otel/opentelemetry-javaagent.jar ]; then
  OTEL=1
  export OTEL_EXPORTER_OTLP_ENDPOINT=${OTEL_EXPORTER_OTLP_ENDPOINT:-http://localhost:4318}
  export OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
  export OTEL_METRIC_EXPORT_INTERVAL=10000
  export OTEL_RESOURCE_ATTRIBUTES=deployment.environment.name=local
  export OTEL_TRACES_SAMPLER=parentbased_traceidratio OTEL_TRACES_SAMPLER_ARG=${OTEL_SAMPLE_RATIO:-0.1}   # ADR-0020
  export QUICKCART_OTLP_METRICS=true    # the apps' own quickcart.* meters (Micrometer OTLP registry)
  echo "OpenTelemetry agent on (traces, logs, metrics → $OTEL_EXPORTER_OTLP_ENDPOINT)"
else
  OTEL=0
fi

echo "building jars..."
./mvnw -q -B -DskipTests package

for app in "${APPS[@]}"; do
  IFS=: read -r name dir port <<<"$app"
  if curl -s -o /dev/null "localhost:$port"; then
    echo "port $port is already in use (another $name?)" >&2; exit 1
  fi
  jar=$(ls "$dir"/target/"$name"-*.jar)
  agent=()
  if [ "$OTEL" = 1 ]; then
    agent=(-javaagent:otel/opentelemetry-javaagent.jar)
  fi
  OTEL_SERVICE_NAME=$name nohup java "${agent[@]+"${agent[@]}"}" -jar "$jar" >"$RUN/$name.log" 2>&1 &
  echo $! >"$RUN/$name.pid"
done

deadline=$((SECONDS + 180))
for app in "${APPS[@]}"; do
  IFS=: read -r name dir port <<<"$app"
  until curl -sf "localhost:$port/actuator/health/readiness" >/dev/null; do
    if ! kill -0 "$(cat "$RUN/$name.pid")" 2>/dev/null; then
      echo "$name exited during startup; last lines of $RUN/$name.log:" >&2
      tail -40 "$RUN/$name.log" >&2; exit 1
    fi
    if [ $SECONDS -ge $deadline ]; then echo "$name not ready after 180s, see $RUN/$name.log" >&2; exit 1; fi
    sleep 1
  done
  echo "  $name ready on :$port"
done
