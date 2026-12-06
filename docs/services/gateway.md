# gateway (:8080)

Spring Cloud Gateway (reactive).

## Routes
| Path | Target | Auth |
|---|---|---|
| `/api/orders/**` | order-service (strip `/api`) | role `customer` or `ops` |
| `/api/stores/**` | inventory-service | public GET, `admin` for writes |
| `/api/riders/**` | dispatch-service | role `rider` |
| `/api/payments/**` | payment-service | `customer` / `ops` |
| `/api/track/**` | tracking-service (`/api/track/{id}` → `/orders/{id}/track`) | `customer` |
| `/webhooks/psp` | payment-service | none (HMAC checked downstream) |

## Cross-cutting
- OAuth2 resource server: validate JWT from Keycloak realm `quickcart` (issuer URI from config). Relay token downstream.
  Downstream services ALSO validate (defense in depth) — cheap with cached JWKS.
- Rate limiting: `RequestRateLimiter` with Redis, key = JWT `sub` (fallback client IP). `POST /api/orders`: 5 req/s burst 10.
- Add `X-Correlation-Id` if missing; echo in response.
- Global CORS for the demo page origin.
- Circuit breaker filter with fallback `503 ProblemDetail` per route.

## Keycloak realm (`infra/keycloak/quickcart-realm.json`)
Realm `quickcart`; roles `customer`, `rider`, `ops`, `admin`; public client `quickcart-web` (PKCE),
confidential client `quickcart-loadtest` (direct grant enabled, for k6 and the rider simulator);
seed users: `customer1..customer5`, `rider1..rider30` (dispatch seeds 30), `ops1`, `admin1` (admin + ops) — the
password and client secret are Keycloak import placeholders filled from `.env` (`.env.example` has local values).

## Implementation decisions (tasks 3.1–3.2, ADR-0012)
- Routes are YAML (`spring.cloud.gateway.server.webflux.routes`); service URIs from `ORDER_URI` etc. `POST /api/orders`
  is its own route so only it carries `RequestRateLimiter` (Redis token bucket, `replenishRate 5`, `burstCapacity 10`,
  key `sub:<subject>` or `ip:<addr>`).
- Security (WebFlux): CORS preflight, health, `POST /webhooks/psp` and `GET /api/stores/**` are open; other
  `/api/stores/**` need `admin`; orders and payments `customer`/`ops`; riders `rider`; `GET /api/track/**`
  `customer`/`ops`; **anything else is denied**, including `/admin/**` and `/fallback/**` (fallbacks are reached by
  forwarding, which does not pass the security filters again).
- ProblemDetail everywhere the gateway answers itself: 401/403 (entry point / denied handler), 429 (a response
  decorator turns `setComplete()` with an error status into a problem body; proxied bodies are written with
  `writeWith` and pass untouched), no route / unexpected errors (`ErrorWebExceptionHandler`), breaker fallbacks.
- Breaker per service (`resilience4j.circuitbreaker.configs.default`: 20 calls, 50%, 10s open) with a 5s time
  limiter. It trips on timeouts and connection errors only, not on a service's own 5xx (e.g. order-service's 503
  `INVENTORY_UNAVAILABLE` reaches the client with its `Retry-After`). A timeout is **504** `UPSTREAM_TIMEOUT`: the
  request may have been processed, so clients retry `POST /orders` with the same Idempotency-Key.
- Bulkhead per service (Spring Cloud CircuitBreaker adds one implicitly; default 25 calls, no wait). Set
  explicitly: 200 concurrent calls, no wait. A full bulkhead is **503** `UPSTREAM_BUSY` + `Retry-After: 1`, and the
  breaker ignores `BulkheadFullException` (B37): our own saturation must not read as the service failing.
  Fallbacks log the cause of every counted failure (B32 lesson).
- Track route: `SetPath=/orders/{orderId}/track`, no breaker (its time limiter would end the stream) and
  `response-timeout: -1` (heartbeats are 15s apart). Query tokens off (ADR-0012 §6).
- `X-Correlation-Id`: a WebFilter before security keeps a safe client value (`[A-Za-z0-9._-]{1,64}`) or makes a UUID,
  forwards it and echoes it; services put it in the MDC (`web-support`).
- Tests: `GatewayIT` (15, WireMock as every service, Redis Testcontainer, test-jar tokens): routing + prefix strip +
  token relay + correlation id, 401/403 bodies, public/admin store rules, webhook without token, `/admin` and
  `/fallback` closed, per-customer 429 with headers, 504 from the time limiter, 503 → `CIRCUIT_OPEN`, a service's 503
  passing through, SSE rewrite, CORS. Mutation-checked: removing the problem decorator, `denyAll`, the timeout
  branch, or the per-subject key each fail a test.
