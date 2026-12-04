COMPOSE = docker compose -f infra/docker-compose.yml --env-file .env

.PHONY: up down logs topics reset verify

up:
	@test -f .env || cp .env.example .env
	$(COMPOSE) up -d

down:
	$(COMPOSE) down

logs:
	$(COMPOSE) logs -f --tail=100

topics:
	$(COMPOSE) run --rm kafka-init

reset:
	$(COMPOSE) down -v

verify:
	./mvnw -q verify

# Claude Code: add psql-<db>, up-all (apps profile), otel-agent, k8s-up targets as phases require.
