# ADR-0012: Keycloak identities equal domain ids; JWT checked at the gateway and again in every service
Status: Accepted (tasks 3.1–3.2)

## Context
Until Phase 3 the caller's identity was a trusted header (`X-Customer-Id`, `X-Rider-Id`). Anyone who could reach
a service could act as anyone. Phase 3 adds Keycloak (realm `quickcart`) and the gateway. Three questions:
which claim is the customer/rider id, where tokens are checked, and how five servlet services share the
configuration without copy-paste drift.

## Decisions
1. **`sub` is the domain id.** The realm import fixes Keycloak user ids: `riderN` = dispatch's seeded rider id,
   `customerN` = `01954a5e-2000-…-N`. Services read `jwt.getSubject()`; no lookup table, no extra claim.
   In production the same holds if the identity provider is the user registry (users are created there first and
   the domain stores their id). If ids had to differ, a `rider_id` user attribute + protocol mapper would carry it.
2. **Defense in depth.** The gateway validates the token and authorizes per route; it forwards the
   `Authorization` header unchanged and every service validates it again (signature via cached JWKS, expiry,
   issuer, **audience `quickcart-api`** added by an audience mapper on both clients). A service reached directly
   (bypassing the gateway, e.g. from inside the cluster) is still protected, and object-level rules (own order,
   own rider path) can only be enforced where the data is.
3. **`libs/web-support`** (new library, servlet only): one `QuickcartSecurity.build(http, rules)` that every
   service calls with its own rules. Around them: health open, `/admin/**` ops/admin, everything else denied
   (fail closed), stateless, no CSRF (no cookies), Keycloak `realm_access.roles` → `ROLE_*`, 401/403 as
   ProblemDetail with a `WWW-Authenticate: Bearer` challenge, `X-Correlation-Id` in the MDC. Its **test-jar**
   generates an RSA key per JVM, issues Keycloak-shaped tokens (`TestTokens`) and replaces the decoder in tests
   with one that trusts that key, keeping the issuer and audience checks. No key is checked in.
   `ProductionDecoderIT` switches the test decoder off and proves the real property-built decoder rejects a wrong
   audience, issuer or key.
4. **Gateway behaviour** (docs/services/gateway.md): Redis token-bucket rate limit on `POST /api/orders` keyed by
   `sub` (IP for anonymous calls); circuit breaker + 5s time limiter per route with ProblemDetail fallbacks
   (504 `UPSTREAM_TIMEOUT` when the call may have happened, 503 `SERVICE_UNAVAILABLE`/`CIRCUIT_OPEN` with
   `Retry-After`); a service's own error responses pass through untouched; no breaker or read timeout on the SSE
   route; `/admin/**` is not routed.
5. **Tokens for tools.** k6, the smoke test and the rider simulator use the password grant on the confidential
   client `quickcart-loadtest` (local only; the seed password and client secret come from `.env` through Keycloak's
   import placeholders, never from the repo). The browser page uses `quickcart-web`: public client, PKCE.
6. **SSE auth.** `EventSource` cannot send headers. Rather than putting tokens in URLs (they end up in access
   logs and browser history), the tracking page reads the stream with `fetch()` and an `Authorization` header.
   `?access_token=` support exists behind `quickcart.security.allow-query-token` (tracking) and
   `quickcart.gateway.allow-query-token-on-track`, both off by default.

## Consequences
- Every IT now sends a bearer token; unauthenticated/forbidden cases are tested per service.
- Keycloak must be up for the apps to accept requests (JWKS fetched on the first token, then cached); the
  services still start without it.
- Realm import is `IGNORE_EXISTING`: changing `quickcart-realm.json` needs the Keycloak container recreated
  (dev mode keeps its data inside the container).
- Not done: token revocation before expiry (15-minute access tokens are the bound), mTLS between services,
  per-route rate limits beyond order placement.
