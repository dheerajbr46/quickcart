COMPOSE = docker compose -f infra/docker-compose.yml --env-file .env

.PHONY: up down logs topics reset verify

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

# Claude Code: add up-all (apps profile), otel-agent, k8s-up targets as phases require.
