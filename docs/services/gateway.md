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
seed users: `customer1..customer5`, `rider1..rider20`, `ops1` — passwords in `.env.example` only.
