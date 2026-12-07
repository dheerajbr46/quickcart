COMPOSE = docker compose -f infra/docker-compose.yml --env-file .env

.PHONY: e2e up down logs topics reset verify apps apps-stop smoke check-isolation check-invariants test-invariants otel-agent images up-all down-all chaos demo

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

# Buildpacks images quickcart/<app>:local for the compose apps profile (no Dockerfiles; ~1 min per app first time).
APP_MODULES = services/gateway,services/order-service,services/inventory-service,services/payment-service,services/dispatch-service,services/tracking-service,tools/mock-psp,tools/rider-simulator
images:
	./mvnw -B -q -DskipTests -DskipITs install   # failsafe ignores -DskipTests here (bug-log B35)
	./mvnw -B -q -DskipTests -pl $(APP_MODULES) spring-boot:build-image

# Infra + every app in containers (needs `make images`; stop infra/run-apps.sh first, same ports).
up-all: .env otel-agent
	$(COMPOSE) --profile apps up -d --wait --wait-timeout 300

down-all: .env
	$(COMPOSE) --profile apps down

# Chaos scenarios (docs/06): make chaos C=C1 | make chaos C=all. Needs `make up-all`.
chaos: .env
	load-tests/chaos/run.sh $(or $(C),all)

# Recorded demo: API scenarios transcript + browser recording of the happy path (needs a Playwright install:
# PLAYWRIGHT_MODULE=<path to node_modules/playwright>).
demo: .env
	load-tests/demo/scenarios.sh | tee docs/demo/scenarios.txt
	set -a; . ./.env; set +a; node load-tests/demo/record-happy-path.mjs

# End to end against the running stack (`make up-all`): one order to DELIVERED through the gateway, then the browser
# checks of sign-in and token handling (ADR-0021). Playwright and Chromium are installed on first use.
e2e: .env load-tests/e2e/node_modules
	load-tests/smoke.sh
	set -a; . ./.env; set +a; node load-tests/e2e/browser-auth.mjs
load-tests/e2e/node_modules: load-tests/e2e/package.json load-tests/e2e/package-lock.json
	cd load-tests/e2e && npm ci --no-audit --no-fund && npx playwright install chromium
	touch load-tests/e2e/node_modules

# Phase 5 (Kubernetes) is not built.
