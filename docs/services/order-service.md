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
