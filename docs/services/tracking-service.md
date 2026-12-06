# tracking-service (:8085, Redis, no Postgres)

## Responsibilities
Live order tracking for customers (SSE), notifications (log-based), and a tiny demo web page.

## Design
- Consumes `order.events`, `dispatch.events`, `rider.locations`.
- Maintains `track:{orderId}` in Redis: `{status, riderId, riderLat, riderLng, etaSeconds, updatedAt}` (TTL 2h).
  Maintains `rider-order:{riderId}` → orderId so a location ping can be mapped to an order.
- **Fan-out across instances:** a consumer instance only sees its partitions, but the SSE client may be
  connected to a different instance. So: consumer updates Redis then `PUBLISH track-updates:{orderId}`;
  every instance subscribes (pattern `track-updates:*`) and pushes to its local `SseEmitter`s for that order.
  (Interview point: why not just consume Kafka in every instance with unique group ids? Discuss trade-offs.)
- Location updates throttled to max 1 push/sec per order.

## REST
- `GET /orders/{id}/track` → `text/event-stream`. On connect: send snapshot from Redis, then stream updates.
  Heartbeat comment every 15s. Auth: owner of the order (or ops). The demo page sends the token in the
  `Authorization` header via `fetch()`; `?access_token=` for EventSource exists behind
  `quickcart.security.allow-query-token`, off by default (ADR-0012).
  A stream ends when the token that opened it expires (the page reconnects with a fresh one); the page keeps tokens
  in memory only and refresh tokens rotate (ADR-0021).
- `GET /` → static `index.html` (Leaflet + OpenStreetMap tiles) showing store, drop-off, moving rider marker, status timeline.

## Notifications
`NotificationSender` interface with `LogNotificationSender` impl: logs "SMS to customer: Your order is out for delivery".
Triggered on CONFIRMED, PICKED_UP, DELIVERED, CANCELLED.

## Tests
- IT: publish events to Kafka → SSE client (WebTestClient / plain HTTP) receives snapshot + updates in order.
- IT: two app instances (two contexts) — client on instance B receives update consumed by instance A.

## Implementation decisions (tasks 3.3–3.4, ADR-0013)
- Listeners (group `tracking-service`; `idIsGroup = false`, see bug-log B29): `order.events` → `OrderStatusChanged`;
  `dispatch.events` → `RiderAssigned` (rider + ETA, sets `rider-order`), `OrderDelivered`/`AssignmentCancelled`
  (compare-and-delete `rider-order`); `rider.locations` → position of the order dispatch says the rider carries.
- `track:{orderId}` hash: status, reason, statusAt, customerId, riderId, etaSeconds, assignedAt, riderLat/Lng,
  locationAt, updatedAt; TTL 2h refreshed on every write. Times stored as epoch microseconds.
- SSE events: `snapshot` (on connect; no customerId), `status` {status, from, reason, at}, `rider` {riderId,
  etaSeconds}, `location` {lat, lng, at}; comment `heartbeat`. A terminal status (DELIVERED/CANCELLED) ends the
  stream; connecting to a finished order returns the final snapshot and closes. Unknown or someone else's order:
  the same 404 `TRACKING_NOT_FOUND` (problem+json whatever the Accept header).
- Notifications: CONFIRMED, PICKED_UP, DELIVERED, CANCELLED, once each (`notified:{order}:{status}` NX), only when
  the status was applied (a stale CONFIRMED arriving after PICKED_UP sends nothing).
- Metrics: `quickcart.tracking.connections` (gauge), `quickcart.tracking.pushed{type}`,
  `quickcart.tracking.location_throttled`, `quickcart.tracking.stale_status`, `quickcart.notifications.sent{status}`.
- Page (`GET /`, static): Keycloak authorization code + PKCE (public client `quickcart-web`), demo order button,
  my orders, Leaflet + OSM map with store, drop-off, moving rider and trail, status timeline, ETA countdown. Reads
  the stream with `fetch()`, reconnects with backoff (0.5s → 10s) until a terminal status; a 404 right after
  placing (view not created yet) is retried. `/config.json` gives it the gateway and Keycloak URLs.
  Screenshot: `docs/images/tracking-live.png`.
- Tests: `TrackingIT` (7): snapshot → live updates → stream closed on DELIVERED, final snapshot after the end, pings
  after delivery ignored; owner/ops/other/anonymous/rider (200/200/404/401/403); stale status ignored; throttle +
  latest position in Redis + heartbeat; replayed old delivery keeps the rider's next order; notifications once;
  listener group ids. `TwoInstancesIT`: instance B (listeners stopped) streams every update consumed by A.
  Mutation-checked: status CAS, throttle, notification dedupe, compare-and-delete, stream end — each fails a test.
- Found only in the browser: the CORS preflight of `/api/track/**` failed (bug-log B30).
