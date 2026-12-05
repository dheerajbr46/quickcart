# inventory-service (:8082, db `inventory_db`)

## Responsibilities
Dark stores, product catalog, per-store prices and stock, reservations (holds) with expiry.

## Schema (V1__init.sql)
```sql
create table store (
  id uuid primary key, name text not null,
  lat double precision not null, lng double precision not null,
  service_radius_m int not null default 3000, active boolean not null default true,
  created_at timestamptz not null default now()
);
create table product (
  sku text primary key, name text not null, category text not null,
  image_url text, created_at timestamptz not null default now()
);
create table store_product (
  store_id uuid references store(id), sku text references product(sku),
  price_minor bigint not null check (price_minor >= 0), currency text not null default 'INR',
  on_hand int not null check (on_hand >= 0),
  reserved int not null default 0 check (reserved >= 0),
  updated_at timestamptz not null default now(),
  primary key (store_id, sku),
  check (reserved <= on_hand)
);
create table reservation (
  id uuid primary key, order_id uuid not null unique, store_id uuid not null,
  status text not null,             -- HELD | CONFIRMED | RELEASED | COMMITTED | EXPIRED
  expires_at timestamptz,           -- null once CONFIRMED
  created_at timestamptz not null default now(), updated_at timestamptz not null default now()
);
create table reservation_line (
  reservation_id uuid references reservation(id), sku text, quantity int not null check (quantity > 0),
  primary key (reservation_id, sku)
);
create index on reservation(expires_at) where status = 'HELD';
-- plus outbox + processed_events from messaging-support
```
Seed data (V2__seed.sql): 3 stores in Hyderabad (e.g. Gachibowli, Madhapur, Kondapur coordinates),
~50 products, stock 20–200 each, plus one `FLASH-001` SKU with `on_hand = 100` in every store.

## Reservation algorithm (the interview centrepiece)
In ONE transaction for `ReserveStock`:
1. If a reservation for `orderId` already exists → re-emit its outcome (idempotent) and return.
2. Sort line items by `sku` (consistent lock order → no deadlocks between multi-item orders).
3. For each item run:
   ```sql
   update store_product
      set reserved = reserved + :qty, updated_at = now()
    where store_id = :store and sku = :sku and on_hand - reserved >= :qty
   ```
   If affected rows = 0 → throw `OutOfStock(sku)` → whole tx rolls back.
4. Insert reservation (HELD, expires_at = now + holdSeconds) + lines; outbox `StockReserved`.
5. On `OutOfStock`: in a NEW transaction write outbox `StockReservationFailed` with the SKUs that
   failed (check all items to report every unavailable SKU) and mark the event processed.

Why: the conditional UPDATE takes a row lock and re-checks the predicate atomically — no lost
updates, no retry storms that optimistic locking would cause on a hot SKU. See ADR-0004.

Other commands:
- `ConfirmReservation`: HELD → CONFIRMED, expires_at = null. If EXPIRED/RELEASED → emit
  `ReservationExpired` (order will cancel + void).
- `ReleaseStock`: HELD|CONFIRMED → RELEASED, `reserved -= qty` per line. Already released / none → still emit `StockReleased`.
- `CommitStock`: CONFIRMED → COMMITTED, `on_hand -= qty, reserved -= qty`.
- **Expiry job** `@Scheduled(fixedDelay=5s)`: `select ... where status='HELD' and expires_at < now() for update skip locked limit 200`
  → release quantities, status EXPIRED, outbox `ReservationExpired`.

## Implementation decisions (task 1.2)
- Line items are validated (1..20 SKUs, 1..10 units each), duplicate SKUs merged, then sorted by SKU.
- Invalid command → `StockReservationFailed(INVALID_REQUEST)`; unknown/inactive store → `STORE_NOT_FOUND`.
- Same orderId, new eventId: HELD/CONFIRMED/COMMITTED → re-emit `StockReserved` (same reservationId);
  RELEASED/EXPIRED → `StockReservationFailed(RESERVATION_<status>)`. Two such commands racing are settled by
  the unique `order_id`: the loser rolls back (its increments too) and is redelivered, then re-emits.
- `ConfirmReservation` on a HELD row whose `expires_at` passed but which the job has not swept yet is
  accepted: its stock was never released. After the sweep the answer is `ReservationExpired`.
- Release, commit and expiry update stock rows one SKU at a time in SKU order (same lock order as reserve);
  a multi-row `UPDATE ... FROM` would lock in an unspecified order and could deadlock with reservations.
- `CommitStock` when not CONFIRMED (and not already COMMITTED) still acks, but logs an error and counts
  `quickcart.inventory.commit_without_reservation`: the saga never commits an unconfirmed order.
- Verified by mutation: replacing the conditional UPDATE with read-check-write oversells (only the
  `reserved <= on_hand` CHECK stops it); removing the SKU sort makes the opposite-order test deadlock.

## REST
| Method | Path | Notes |
|---|---|---|
| GET | `/stores/nearest?lat=&lng=` | nearest active store whose radius covers the point (haversine in SQL or Java; ≤ 50 stores so Java is fine). Cache store list in Redis/Caffeine. 404 if none |
| GET | `/stores/{id}/products?category=&page=` | catalog with price + `available = on_hand - reserved` |
| GET | `/stores/{id}/prices?skus=a,b` | used by order-service for pricing |
| POST | `/admin/stores/{id}/stock` | restock `{sku, delta}` (admin role) |

Catalog reads: Redis cache for product list per store (TTL 30s); availability always from DB.

## Tests that must exist
- Unit: line-item sorting, state transitions of reservation.
- IT: `reserve_200ConcurrentOrdersForStockOf100_exactly100Succeed_noNegativeStock` (ExecutorService + CountDownLatch against real Postgres).
- IT: multi-item orders in opposite SKU order concurrently → no deadlock.
- IT: duplicate `ReserveStock` (same eventId, and same orderId with new eventId) → one reservation.
- IT: expiry job releases held stock and emits `ReservationExpired`.
- IT: Release after Commit is a no-op that still acks.
