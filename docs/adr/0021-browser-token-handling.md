# ADR-0021: Tokens in memory, rotating refresh tokens, streams end with their token

**Status:** accepted (2026-12-06) · extends ADR-0012

## Context
A review of token handling found four gaps on the browser side (the services already validate every access token's
signature, issuer, audience and expiry, ADR-0012):
1. The tracking page kept access and refresh tokens in `sessionStorage`, readable by any script injected into the page.
2. Refresh tokens did not rotate: a stolen one worked until the Keycloak session ended.
3. A failed refresh (session ended, token revoked) left the page in an error state instead of signing in again.
4. An SSE stream was authorized once, when it opened, and then lived up to 30 minutes — longer than the 15-minute
   access token that opened it.

## Decision
1. **Tokens only in memory.** After a reload the page signs in again silently: an authorization-code + PKCE
   redirect with `prompt=none`, which Keycloak answers at once with a code while its session cookie is valid, or with
   `error=login_required` (the page then shows the login button). `sessionStorage` holds only one-time PKCE values
   and a `signedIn` hint, never a token. An open `?order=` survives the redirect.
2. **Rotation:** realm `revokeRefreshToken: true`, `refreshTokenMaxReuse: 0`. Each refresh token works once; the
   response carries the next. Reusing an old one is refused (and is the signal that it was stolen).
3. **One refresh at a time** in the page (a shared promise), because with rotation a second, parallel refresh with
   the same token would be refused and sign the user out. If the refresh fails, the page signs in again.
4. **Streams end when their token expires:** `SseEmitter` timeout = min(30 min, token expiry − now), at least 1 s.
   The page already reconnects with backoff, now with a fresh token; a revoked user loses the live view within one
   access-token lifetime.

## Consequences
- XSS can still act as the user while the page is open (any SPA can be driven by injected script); it can no
  longer copy tokens out to use later. A backend-for-frontend (tokens in an HttpOnly cookie on the server side) is
  the next step, at the cost of a server-side session.
- A reload costs one redirect to Keycloak and back (~100 ms locally) instead of reading stored tokens.
- Machine clients are unaffected: k6 and the smoke script finish within one access token; the rider simulator signs
  in again 60 s before expiry rather than refreshing.
- Tests: `TrackControllerTest` (timeout arithmetic), `TrackingIT` (a stream opened with a 3 s token is closed by the
  server); the browser flows were checked by hand in Chromium (reload, parallel refresh, failed refresh) — see the commit.
