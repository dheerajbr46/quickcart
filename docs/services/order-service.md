# order-service (:8081, db `order_db`)

## Responsibilities
Accept orders, own order lifecycle, orchestrate the saga. Full saga rules: `docs/04-order-saga.md`.

## Components
- `api/OrderController` — `POST /orders`, `GET /orders/{id}`, `GET /orders?customerId=&page=`
- `application/PlaceOrderService` — idempotency, store lookup, pricing, persist + first command
- `application/OrderSagaOrchestrator` — one method per reply event; pure transition logic delegated to domain
- `domain/Order`, `domain/OrderStatus`, `domain/SagaInstance`, `domain/SagaStep`
- `application/SagaTimeoutScanner` — scheduled, `SKIP LOCKED`
- `messaging/ReplyListeners` — `@KafkaListener` on `inventory.events`, `payment.events`, `dispatch.events`
- `client/InventoryClient` — `RestClient` + Resilience4j (timeout 500ms, circuit breaker, retry 2x on GET only)

## Domain rules
- `Order.apply(event)` returns a `Transition` (from, to, commands, outcome, reason). A reply that does not fit
  the current state is **not** an exception: it returns outcome `STALE` (saga rule 3). Throwing would make the
  consumer retry and dead-letter a harmless duplicate. Keep this pure so the whole saga is unit-testable.
- Saga state (`SagaInstance`: step, deadline, pending compensations) lives on the order; a timeout that only
  alerts (RIDER_ASSIGNED, PICKED_UP) clears the deadline so the scanner fires it once.
- Totals: `itemsSubtotal = Σ price × qty`; `deliveryFee` from config (default 2500 paise); `total = subtotal + fee`.
- Max 20 line items, max qty 10 per SKU (validation).

## Implementation decisions (task 1.4)
- Idempotency: unique `(customer_id, idempotency_key)` + `ON CONFLICT DO NOTHING` (ADR-0008). Replays return
  `202` with header `Idempotent-Replayed: true` and the order's *current* status. Remote calls happen before
  the transaction; the transaction only writes order + saga + history + outbox.
- Placement is recorded as a transition `null → PENDING` (history row + `OrderStatusChanged` with `fromStatus=null`).
- Prices come from inventory, never from the client, and are frozen in `items`. Unknown SKU → 422
  `PRODUCT_NOT_AVAILABLE`; quoted availability < quantity → 409 `OUT_OF_STOCK` (fail fast; the reservation is
  still the authority). Inventory down/slow/circuit open → 503 `INVENTORY_UNAVAILABLE` with `Retry-After: 2`.
- Resilience4j: Retry(max 3 attempts, 50ms) wraps CircuitBreaker(20-call window, 50%, 5s open). Only
  `InventoryUnavailableException` is retried; an open breaker fails fast; unexpected 4xx are ignored by the breaker.
- `GET /orders/{id}` answers 404 for another customer's order (ids cannot be probed).
- `customerId` comes from header `X-Customer-Id` until Phase 3 (JWT).

## Implementation decisions (task 1.5)
- One listener on `inventory.events`, `payment.events`, `dispatch.events` → `OrderSagaOrchestrator.onReply`, inside
  `IdempotentHandler` (dedupe row + load + decide + save + outbox in one transaction).
- **Every reply bumps `orders.version`, even an ack or a stale reply.** Replies for one order arrive on three
  topics, so they can be processed concurrently; this makes each decision use the latest committed state. The
  loser of a race gets `OptimisticLockingFailureException`, rolls back and is redelivered (retryable in the
  `DefaultErrorHandler`). Verified: three compensation acks in parallel always end CANCELLED; removing the version
  check loses an ack in the first round.
- A reply for an unknown order is logged and counted (`quickcart.saga.unknown_order`), not retried.
- Metrics: `quickcart.orders.status{status}`, `quickcart.saga.duration{outcome}`, `quickcart.saga.stale_reply{type,status}`,
  `quickcart.saga.late_reply{type}`, `quickcart.saga.duplicate_reply{type}`.

## Security
- `customerId` comes from the JWT `sub` claim (gateway forwards the token; service validates as resource server).
- Customers only see their own orders; role `ops` sees all.

## Tests that must exist
- Unit: full transition table incl. every late-reply case in the saga doc (parameterized test).
- IT: happy path with fake participants (a test-only listener that auto-replies) → DELIVERED.
- IT: payment failure → CANCELLED, ReleaseStock sent, history recorded.
- IT: timeout scanner with 2 concurrent scanner threads → each saga timed out exactly once.
- IT: idempotent POST — same key twice → same orderId, one outbox ReserveStock; different body → 422.
- IT: duplicate reply event → state unchanged, no duplicate commands.
