-- Snapshot tables for the invariant checker (load-tests/check-invariants.sh). Filled from the four service
-- databases into a throwaway database, so cross-service invariants can be joined. Invariants local to one service
-- (ledger balance, stock counters, rider/assignment consistency, outbox backlog) are computed inside that service's
-- database in a single statement, i.e. from one consistent snapshot, and arrive here as rows already.
create table snap_meta (taken_at timestamptz not null);

-- order_db
create table snap_order (id uuid primary key, status text not null, updated_at timestamptz not null,
                         step_deadline timestamptz);
-- inventory_db
create table snap_reservation (order_id uuid primary key, status text not null);
-- payment_db
create table snap_payment (order_id uuid primary key, status text not null, journal_entries int not null);
-- dispatch_db
create table snap_assignment (order_id uuid primary key, status text not null);

-- Local violations, computed in the owning database: (service, check, id, detail).
create table snap_local_violation (service text not null, check_name text not null, id text not null, detail text);
