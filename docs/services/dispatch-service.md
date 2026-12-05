# dispatch-service (:8084, db `dispatch_db`, Redis)

## Responsibilities
Rider registry and availability, nearest-rider matching, offer/accept with timeouts, pickup and delivery.

## Schema
```sql
create table rider (
  id uuid primary key, name text not null, phone text,
  home_store_id uuid,
  status text not null,          -- OFFLINE | AVAILABLE | OFFERED | ASSIGNED
  current_order_id uuid,
  version bigint not null default 0, updated_at timestamptz not null default now()
);
create table assignment (
  id uuid primary key, order_id uuid not null unique, store_id uuid not null,
  pickup_lat double precision, pickup_lng double precision, dropoff_lat double precision, dropoff_lng double precision,
  status text not null,          -- SEARCHING | OFFERED | ASSIGNED | PICKED_UP | DELIVERED | FAILED | CANCELLED
  rider_id uuid, attempts int not null default 0,
  offer_expires_at timestamptz, search_deadline timestamptz not null,
  created_at timestamptz not null default now(), updated_at timestamptz not null default now()
);
create table offer_log (id bigserial primary key, assignment_id uuid, rider_id uuid, outcome text, at timestamptz default now());
```

## Redis
- `GEO riders:available` — members = riderId, updated from `rider.locations` when rider status is AVAILABLE;
  removed when OFFERED/ASSIGNED/OFFLINE.
- `rider:last:{riderId}` hash {lat,lng,at} TTL 60s (stale riders drop out).

Redis is the **index**, Postgres is the **source of truth** for who is assigned.

## Matching algorithm
On `AssignRider`: create assignment SEARCHING (search_deadline = now + 10 min), then `tryOffer(assignment)`:
1. `GEOSEARCH riders:available FROMLONLAT <pickup> BYRADIUS 3 km ASC COUNT 10`
2. Skip riders already in `offer_log` for this assignment (they declined/timed out).
3. Claim atomically in DB:
   `update rider set status='OFFERED', current_order_id=:o, version=version+1 where id=:r and status='AVAILABLE'`
   → 0 rows means someone else got them; try next candidate.
4. Assignment OFFERED, `offer_expires_at = now + 30s`, ZREM rider from GEO set. Rider sees offer via
   `GET /riders/{id}/offer` (simulator polls every 2s).
5. No candidates → stay SEARCHING; retry job re-runs `tryOffer` every 5s until `search_deadline`
   → FAILED + `RiderAssignmentFailed(NO_RIDERS_AVAILABLE)`.

**Offer expiry job** (`SKIP LOCKED`, every 2s): expired OFFERED → rider back to AVAILABLE, log TIMEOUT, assignment SEARCHING, `tryOffer` next.

## Implementation decisions (task 1.8)
- 30 riders seeded with fixed ids `01954a5e-1000-7000-8000-0000000000NN` (10 per store), all OFFLINE; the
  simulator uses the same ids. Riders become matchable after `POST /online` **and** a location ping.
- Two layers stop double-booking: the conditional claim (`… where status = 'AVAILABLE'`) and a partial unique
  index `assignment(rider_id) where status in (OFFERED, ASSIGNED, PICKED_UP)`. Removing the claim's guard makes the
  concurrency IT fail on the index (verified).
- `rider.locations` consumer skips `processed_events`: a position overwrites the previous one (idempotent by
  nature) and pings are keyed by riderId (ordered). Unknown riders are counted and ignored.
- Stale index entries (no `rider:last` within 60s, or DB says not AVAILABLE) are removed when met during matching.
- Haversine lives on the contract `GeoPoint.distanceMetresTo` (shared by dispatch and the simulator).
- ETA = (rider→store + store→customer) / 20 km/h.
- Offer expiry and the search deadline (FAILED + `RiderAssignmentFailed`) are Phase 2 (2.5).

## Rider REST (role `rider`; riderId from JWT)
| Method | Path | Effect |
|---|---|---|
| POST | `/riders/{id}/online` / `/offline` | status change |
| GET | `/riders/{id}/offer` | current offer or 204 |
| POST | `/riders/{id}/offers/{orderId}/accept` | OFFERED→ASSIGNED, outbox `RiderAssigned(etaSeconds)` (ETA = haversine / 20 km/h) |
| POST | `/riders/{id}/offers/{orderId}/decline` | back to AVAILABLE, try next rider |
| POST | `/riders/{id}/orders/{orderId}/pickup` | outbox `OrderPickedUp` |
| POST | `/riders/{id}/orders/{orderId}/deliver` | outbox `OrderDelivered`, rider AVAILABLE |

All transitions validate the rider owns the assignment and state is correct (409 otherwise).

`CancelAssignment`: any non-terminal state → CANCELLED, free rider if held, ack `AssignmentCancelled`.

## Tests that must exist
- IT (Redis + Postgres Testcontainers): two orders, one rider, concurrent `AssignRider` → rider offered exactly once.
- IT: offer timeout → next nearest rider gets it.
- IT: no riders → `RiderAssignmentFailed` after (shortened) deadline.
- IT: accept after offer expired → 409.
- Unit: haversine + ETA.
