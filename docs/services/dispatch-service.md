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

## Implementation decisions (task 2.5)
- `OfferExpiryJob` (every `expiry-interval`, 2s) and `SearchRetryJob` (every `retry-interval`, 5s) have the saga
  scanner's shape (ADR-0009): due order ids are read **without** locks, then one transaction per assignment that
  locks it with `FOR UPDATE SKIP LOCKED` **if it is still in the expected status**, and re-checks. One bad row can't
  stall the batch (errors counted in `quickcart.dispatch.job_errors{job}`), and instances share the work. (Before,
  the retry job locked 50 rows in one transaction.)
- Expiry: OFFERED with `offer_expires_at <= now` → assignment SEARCHING (rider cleared), offer_log TIMEOUT, rider
  AVAILABLE and back in the GEO index, then search again. Race with the rider's accept: whoever locks the row first
  wins. Accept first → the job skips the row (SKIP LOCKED) and next pass it is ASSIGNED. Job first → accept finds
  it SEARCHING → 409 `OFFER_NOT_AVAILABLE`. Accept also refuses an expired offer by itself.
- Deadline: every path that searches (retry job, offer expiry, decline) goes through `searchOrFail`: past
  `search_deadline` → FAILED (compare-and-set from SEARCHING) + `RiderAssignmentFailed(NO_RIDERS_AVAILABLE)` once;
  the saga then cancels the order. A redelivered `AssignRider` for a FAILED assignment re-announces the failure.
- A rider is never re-offered the same order because of the `OFFERED` offer_log row written at offer time; the
  TIMEOUT/DECLINED rows are the audit trail.
- Metrics: `quickcart.dispatch.offers_expired`, `quickcart.dispatch.assignments_failed`, `quickcart.dispatch.job_errors{job}`.
- Tests: `DispatchFailuresIT` runs the real scheduled jobs with offer TTL 1s and deadline 4s: an unanswered offer
  moves R1 → R2 → nobody → FAILED, with offer log `OFFERED R1, TIMEOUT R1, OFFERED R2, TIMEOUT R2` and exactly one
  `RiderAssignmentFailed`; no riders → FAILED no earlier than the deadline; an accepted offer is never expired.
  `DispatchIT` adds: expiry job → next nearest; a row locked by a rider action is skipped, not waited on; decline
  after the deadline → FAILED; retry job fails a past-deadline search once. Mutation-checked: removing SKIP LOCKED,
  the deadline check, freeing the rider, or the TIMEOUT log each fail a test.

## Rider REST (role `rider`; riderId from JWT)
| Method | Path | Effect |
|---|---|---|
| POST | `/riders/{id}/online` / `/offline` | status change |
| GET | `/riders/{id}/offer` | current offer or 204 |
| GET | `/riders/{id}/assignment` | the order the rider holds (ASSIGNED or PICKED_UP) or 204; lets a restarted rider app carry on (B45) |
| POST | `/riders/{id}/offers/{orderId}/accept` | OFFERED→ASSIGNED, outbox `RiderAssigned(etaSeconds)` (ETA = haversine / 20 km/h) |
| POST | `/riders/{id}/offers/{orderId}/decline` | back to AVAILABLE, try next rider |
| POST | `/riders/{id}/orders/{orderId}/pickup` | outbox `OrderPickedUp` |
| POST | `/riders/{id}/orders/{orderId}/deliver` | outbox `OrderDelivered`, rider AVAILABLE |

All transitions validate the rider owns the assignment and state is correct (409 otherwise). A repeat of an action
that already succeeded for this rider (accept when ASSIGNED, pickup when PICKED_UP, deliver when DELIVERED) answers
success again and emits nothing (ADR-0015, B36): rider apps retry after lost responses.
`CancelAssignment` for a PICKED_UP/DELIVERED assignment is refused: no `AssignmentCancelled`; `OrderPickedUp`
(+ `OrderDelivered`) is published again so the saga goes forward (ADR-0016, B39).
Since 3.2 the caller is the JWT `sub` (Keycloak user id = rider id, ADR-0012); a path `{id}` that is not the
caller is 403 `NOT_YOUR_RIDER`, a token without role `rider` is 403 `FORBIDDEN`.

`CancelAssignment`: any non-terminal state → CANCELLED, free rider if held, ack `AssignmentCancelled`.

## Tests that must exist
- IT (Redis + Postgres Testcontainers): two orders, one rider, concurrent `AssignRider` → rider offered exactly once.
- IT: offer timeout → next nearest rider gets it.
- IT: no riders → `RiderAssignmentFailed` after (shortened) deadline.
- IT: accept after offer expired → 409.
- Unit: haversine + ETA.
