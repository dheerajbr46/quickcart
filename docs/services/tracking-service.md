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
  Heartbeat comment every 15s. Auth: owner of the order (token via query param `access_token` for EventSource, local profile only).
- `GET /` → static `index.html` (Leaflet + OpenStreetMap tiles) showing store, drop-off, moving rider marker, status timeline.

## Notifications
`NotificationSender` interface with `LogNotificationSender` impl: logs "SMS to customer: Your order is out for delivery".
Triggered on CONFIRMED, PICKED_UP, DELIVERED, CANCELLED.

## Tests
- IT: publish events to Kafka → SSE client (WebTestClient / plain HTTP) receives snapshot + updates in order.
- IT: two app instances (two contexts) — client on instance B receives update consumed by instance A.
