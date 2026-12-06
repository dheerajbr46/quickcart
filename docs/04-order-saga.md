# 04 — Order Saga (orchestrated by order-service)

## States
```mermaid
stateDiagram-v2
  [*] --> PENDING
  PENDING --> STOCK_RESERVED: StockReserved
  PENDING --> CANCELLED: StockReservationFailed / timeout
  STOCK_RESERVED --> CONFIRMED: PaymentAuthorized (+ConfirmReservation)
  STOCK_RESERVED --> CANCELLING: PaymentAuthorizationFailed / timeout
  CONFIRMED --> RIDER_ASSIGNED: RiderAssigned
  CONFIRMED --> CANCELLING: RiderAssignmentFailed / timeout
  RIDER_ASSIGNED --> PICKED_UP: OrderPickedUp (+CommitStock, +CapturePayment)
  PICKED_UP --> DELIVERED: OrderDelivered
  CANCELLING --> CANCELLED: all compensations acknowledged
  CANCELLING --> PICKED_UP: OrderPickedUp before the assignment cancel was answered (pivot, ADR-0016)
  DELIVERED --> [*]
  CANCELLED --> [*]
```
`CONFIRMED` is customer-visible: stock held + payment authorized.
No cancellation after `RIDER_ASSIGNED` in v1 (customer cancel is a stretch goal).

## Step table
| From | Send | Expect | Timeout (configurable) | On failure/timeout |
|---|---|---|---|---|
| PENDING | ReserveStock(holdSeconds=300) | StockReserved | 20s (> Kafka failover, ADR-0017) | CANCELLED (send ReleaseStock defensively) |
| STOCK_RESERVED | AuthorizePayment | PaymentAuthorized | 45s | CANCELLING: VoidPayment + ReleaseStock |
| CONFIRMED | AssignRider | RiderAssigned | 10 min | CANCELLING: CancelAssignment, then (on AssignmentCancelled) VoidPayment + ReleaseStock |
| RIDER_ASSIGNED | — (wait for rider) | OrderPickedUp | 30 min | alert only (metric + log), no auto-cancel |
| PICKED_UP | CommitStock, CapturePayment | OrderDelivered | 60 min | alert only |

## Persistence
```sql
orders(id uuid pk, customer_id text, store_id uuid, status text,
       items jsonb,                                   -- [{sku, quantity, unitPriceMinor}], prices frozen at placement
       items_subtotal_minor bigint, delivery_fee_minor bigint, total_minor bigint, currency text,
       pickup_lat, pickup_lng,                        -- store location, needed for AssignRider
       dropoff_lat double precision, dropoff_lng double precision,
       payment_method_token text, cancel_reason text, rider_id uuid,
       idempotency_key text, request_hash text, version bigint, created_at, updated_at,
       unique (customer_id, idempotency_key))          -- per customer, see ADR-0008

saga_instance(order_id uuid pk, current_step text, step_deadline timestamptz,
              pending_compensations text[],  -- e.g. {VOID_PAYMENT, RELEASE_STOCK}
              version bigint, updated_at timestamptz)
create index on saga_instance(step_deadline) where step_deadline is not null;

order_status_history(id bigserial, order_id uuid, from_status text, to_status text, reason text, at timestamptz)
```

## Orchestrator rules
1. **One transaction per reply:** load order + saga with optimistic lock → validate transition →
   update state → write next command(s) + `OrderStatusChanged` to outbox → mark event processed.
2. **Timeout scanner:** `@Scheduled(fixedDelay = 1s)` reads up to 100 due order ids (no lock), then times out
   each in its own transaction: lock the `orders` row `for update skip locked` with the deadline re-checked, then
   the timeout path. Same lock order as reply handling (no deadlock), one saga's failure doesn't roll back the
   others, safe with multiple order-service instances (ADR-0009).
3. **Late replies:** a reply that doesn't match the current step is NOT an error:
   - `PaymentAuthorized` arriving while CANCELLING/CANCELLED → send `VoidPayment` (money must never be stuck).
   - `StockReserved` while CANCELLED → send `ReleaseStock`.
   - `RiderAssigned` while CANCELLING/CANCELLED → send `CancelAssignment`.
   - `ReservationExpired` while CONFIRMED (payment took longer than the hold) → CANCELLING: VoidPayment
     (+ CancelAssignment if already sent). Stock is already released by inventory.
     The same applies in RIDER_ASSIGNED (the `ReservationConfirmed`/`ReservationExpired` reply can arrive after
     the rider): the stock no longer exists, so the order cannot be fulfilled. This is the only cancellation
     after RIDER_ASSIGNED and it is system-initiated, not a customer cancel.
     In STOCK_RESERVED it is stale: `ConfirmReservation` is sent on authorization and will itself be
     answered with `ReservationExpired`, which then cancels as above.
   - `ReservationConfirmed`, `StockCommitted`, `PaymentCaptured` are acks: record them, no state change.
   - Anything else stale → log at WARN with metric `quickcart.saga.stale_reply`, ignore.
4. **Compensation tracking:** CANCELLING keeps a set of pending compensations; each ack
   (`PaymentVoided`, `StockReleased`, `AssignmentCancelled`) removes one; empty set → CANCELLED.
   **Order (ADR-0016, B39):** when the assignment is among them, `CancelAssignment` is sent first and alone;
   `VoidPayment`/`ReleaseStock` go out only when `AssignmentCancelled` arrives. If `OrderPickedUp` arrives instead
   (the rider had the goods; their events were late), the saga passes the pivot: the cancellation is abandoned,
   the order goes to PICKED_UP and CommitStock + CapturePayment are sent.
5. Compensation commands are idempotent on the participant side. They are acknowledged, except a
   `CancelAssignment` after pickup: dispatch refuses it and re-announces `OrderPickedUp` (+ `OrderDelivered`).
6. Metrics: `quickcart.saga.duration{outcome}`, `quickcart.orders.status{status}` counter,
   `quickcart.saga.timeouts{step}`.

## API
- `POST /orders` → body `{customerId (from JWT), dropoff:{lat,lng}, items:[{sku,quantity}], paymentMethodToken}`
  1. Idempotency: lookup by `Idempotency-Key`; if exists with same `request_hash` return the stored order; different hash → 422.
  2. Resolve store: call inventory `GET /stores/nearest?lat&lng` (sync, with timeout + circuit breaker). No store → 422 `NO_STORE_IN_RANGE`.
  3. Price: call inventory `GET /stores/{id}/prices?skus=` (sync) → compute subtotal + delivery fee (flat ₹25 in config).
  4. Persist order PENDING + saga + outbox `ReserveStock` in one tx. Return `202 {orderId, status}`.
- `GET /orders/{id}` → order with status history. Customers can only read their own orders.
