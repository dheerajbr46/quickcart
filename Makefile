COMPOSE = docker compose -f infra/docker-compose.yml --env-file .env

.PHONY: up down logs topics reset verify apps apps-stop smoke check-isolation check-invariants test-invariants otel-agent

# Compose is run with --env-file .env, so every compose target needs the file to exist.
.env:
	cp .env.example .env

# Returns once every container is healthy and the topics exist.
up: .env
	$(COMPOSE) up -d --wait --wait-timeout 300

down: .env
	$(COMPOSE) down

logs: .env
	$(COMPOSE) logs -f --tail=100

topics: .env
	$(COMPOSE) run --rm kafka-init

reset: .env
	$(COMPOSE) down -v

verify:
	./mvnw -q verify

# make psql-order | psql-inventory | psql-payment | psql-dispatch (connects as that service's own user)
psql-%: .env
	$(COMPOSE) exec postgres psql -U $*_svc -d $*_db

# Each service user can reach only its own database. Needs `make up`.
check-isolation: .env
	infra/check-db-isolation.sh

# Happy-path apps as local JVMs (logs in .run/). Needs `make up`.
apps: .env
	infra/run-apps.sh start

apps-stop:
	infra/run-apps.sh stop

# One order end to end; exit 0 only if it reaches DELIVERED within 2 minutes.
smoke:
	load-tests/smoke.sh

# Cross-service invariants over all four databases (exit 1 on violations). Run after every chaos/load run.
check-invariants: .env
	load-tests/check-invariants.sh

# Proves every invariant check fires: fixture + corruptions inside rolled-back transactions. Needs `make up`.
test-invariants: .env
	load-tests/check-invariants.sh --selftest

# OpenTelemetry Java agent (traces, logs and JVM/HTTP metrics to the lgtm container). Pinned and checksum-verified;
# infra/run-apps.sh attaches it when the jar is present (OTEL=0 to run without).
OTEL_AGENT_VERSION = 2.34.0
OTEL_AGENT_URL = https://repo1.maven.org/maven2/io/opentelemetry/javaagent/opentelemetry-javaagent/$(OTEL_AGENT_VERSION)/opentelemetry-javaagent-$(OTEL_AGENT_VERSION).jar
otel-agent: otel/opentelemetry-javaagent.jar
otel/opentelemetry-javaagent.jar:
	mkdir -p otel
	curl -fsSL -o otel/agent.download $(OTEL_AGENT_URL)
	echo "$$(curl -fsSL $(OTEL_AGENT_URL).sha1)  otel/agent.download" | shasum -a 1 -c -
	mv otel/agent.download otel/opentelemetry-javaagent.jar

# Claude Code: add up-all (apps profile), otel-agent, k8s-up targets as phases require.
