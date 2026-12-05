#!/usr/bin/env bash
# Cross-service invariant checker (docs/06-testing-load-chaos.md). Run after every chaos scenario or load test.
#
# Each service owns its database, so no single query can see an order, its reservation, its payment and its
# rider. This script copies a small snapshot from each database into a throwaway database (`invariants_check`) and
# runs load-tests/check-invariants.sql there. Invariants local to one service are computed inside that database in
# one statement (one consistent snapshot) by load-tests/invariants/local-<service>.sql.
# It connects as the Postgres superuser through the container: an operator tool, not a service, so database-per-
# service isolation (service users) is unaffected.
#
#   load-tests/check-invariants.sh             exit 0 = all hold, 1 = violations (listed), 2 = could not run
#   load-tests/check-invariants.sh --selftest  proves every check fires (fixture + rolled-back corruption)
#
# Environment (seconds): GRACE=60 (in-flight allowance), CANCELLING_MAX=120, RIDER_ASSIGNED_MAX=1800, PICKED_UP_MAX=3600.
# Needs `make up` and the services to have run once (migrations).
set -euo pipefail
cd "$(dirname "$0")/.."
[ -f .env ] && { set -a; . ./.env; set +a; }
PGUSER="${POSTGRES_USER:-quickcart}"
GRACE="${GRACE:-60}"
CANCELLING_MAX="${CANCELLING_MAX:-120}"
RIDER_ASSIGNED_MAX="${RIDER_ASSIGNED_MAX:-1800}"
PICKED_UP_MAX="${PICKED_UP_MAX:-3600}"
SCRATCH=invariants_check
DIR=load-tests/invariants

psql_db() {   # psql_db <database> [psql args...]; SQL on stdin unless -c is given
  local db="$1"; shift
  docker compose -f infra/docker-compose.yml --env-file .env exec -T postgres \
    psql -X -q -v ON_ERROR_STOP=1 -U "$PGUSER" -d "$db" "$@"
}

with_grace() { sed "s/:grace/${GRACE}/g" "$1"; }

# copy <source db> <snapshot table> <select statement>
copy() {
  printf 'copy (%s) to stdout with (format csv);\n' "$3" | psql_db "$1" \
    | psql_db "$SCRATCH" -c "copy $2 from stdin with (format csv)"
}

create_scratch() {
  drop_scratch
  psql_db postgres -c "create database $SCRATCH" >/dev/null
  psql_db "$SCRATCH" < "$DIR/snapshot-schema.sql"
}

drop_scratch() {
  psql_db postgres -c "drop database if exists $SCRATCH" >/dev/null 2>&1 || true
}

run_checks() {
  psql_db "$SCRATCH" -t -A -F ' | ' -v grace="$GRACE" -v cancelling_max="$CANCELLING_MAX" \
    -v rider_assigned_max="$RIDER_ASSIGNED_MAX" -v picked_up_max="$PICKED_UP_MAX" < load-tests/check-invariants.sql
}

snapshot() {
  psql_db "$SCRATCH" -c "insert into snap_meta values (now())"
  copy order_db snap_order "select o.id, o.status, o.updated_at, s.step_deadline from orders o left join saga_instance s on s.order_id = o.id"
  copy inventory_db snap_reservation "select order_id, status from reservation"
  copy payment_db snap_payment "select p.order_id, p.status, (select count(*) from journal_entry j where j.payment_id = p.id) from payment p"
  copy dispatch_db snap_assignment "select order_id, status from assignment"
  for service in order inventory payment dispatch; do
    copy "${service}_db" snap_local_violation "$(with_grace "$DIR/local-$service.sql")"
  done
}

check() {
  trap drop_scratch EXIT
  create_scratch
  snapshot
  local orders violations
  orders=$(psql_db "$SCRATCH" -t -A -c "select count(*) from snap_order")
  violations=$(run_checks)
  if [ -n "$violations" ]; then
    echo "INVARIANT VIOLATIONS (check | id | detail):"
    echo "$violations"
    echo "$(echo "$violations" | wc -l | tr -d ' ') violation(s) over $orders orders"
    exit 1
  fi
  echo "ok: all invariants hold over $orders orders (grace ${GRACE}s)"
}

# --selftest: (1) the cross-service checks over a fixture with one good and one bad case per check;
# (2) each local check against the real service databases, inside a transaction that corrupts one row and is
# rolled back, so nothing is changed.
selftest() {
  trap drop_scratch EXIT
  local failures=0
  create_scratch
  psql_db "$SCRATCH" < "$DIR/selftest-fixture.sql"
  local actual expected
  actual=$(GRACE=60 CANCELLING_MAX=120 RIDER_ASSIGNED_MAX=1800 PICKED_UP_MAX=3600 run_checks | cut -d'|' -f1-2 | sed 's/ *$//; s/ | /|/' | sort)
  expected=$(grep -v '^#' "$DIR/selftest-expected.txt" | sort)
  if [ "$actual" != "$expected" ]; then
    echo "FAIL cross-service checks. diff expected actual:"
    diff <(echo "$expected") <(echo "$actual") || true
    failures=$((failures + 1))
  else
    echo "ok: cross-service checks: $(echo "$expected" | wc -l | tr -d ' ') expected violations found, no others"
  fi
  # <database> <expected check> <corruption SQL>
  local cases=(
    "order_db|outbox_backlog|insert into outbox (id, topic, message_key, bucket, event_type, payload, created_at) values (gen_random_uuid(), 't', 'k', 0, 'X', '{}', now() - interval '1 hour')"
    "inventory_db|reserved_counter_mismatch|update store_product set reserved = reserved + 1 where (store_id, sku) = (select store_id, sku from store_product where on_hand > reserved limit 1)"
    # Postgres already forbids this (check reserved <= on_hand); drop the constraint inside the rolled-back transaction.
    "inventory_db|oversold|alter table store_product drop constraint store_product_check; update store_product set reserved = on_hand + 1 where (store_id, sku) = (select store_id, sku from store_product limit 1)"
    "payment_db|unbalanced_journal|with p as (insert into payment (id, order_id, customer_id, store_id, amount_minor, items_subtotal_minor, delivery_fee_minor, currency, status) values (gen_random_uuid(), gen_random_uuid(), 'c', gen_random_uuid(), 100, 100, 0, 'INR', 'CAPTURED') returning id), j as (insert into journal_entry (id, payment_id) select gen_random_uuid(), id from p returning id) insert into ledger_line (journal_entry_id, account_code, direction, amount_minor) select id, 'PSP_CLEARING', 'DEBIT', 100 from j"
    "payment_db|payment_unresolved|insert into payment (id, order_id, customer_id, store_id, amount_minor, items_subtotal_minor, delivery_fee_minor, currency, status, updated_at) values (gen_random_uuid(), gen_random_uuid(), 'c', gen_random_uuid(), 100, 100, 0, 'INR', 'AUTH_UNKNOWN', now() - interval '1 hour')"
    "dispatch_db|rider_busy_without_assignment|update rider set status = 'ASSIGNED', current_order_id = gen_random_uuid() where id = (select id from rider where status in ('OFFLINE', 'AVAILABLE') limit 1)"
    "dispatch_db|search_past_deadline|insert into assignment (id, order_id, store_id, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, status, search_deadline) values (gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), 0, 0, 0, 0, 'SEARCHING', now() - interval '1 hour')"
  )
  local item db name corruption out
  for item in "${cases[@]}"; do
    IFS='|' read -r db name corruption <<< "$item"
    local service="${db%_db}"
    out=$( { echo "begin;"; echo "$corruption;"; with_grace "$DIR/local-$service.sql"; echo ";"; echo "rollback;"; } \
           | psql_db "$db" -t -A -F '|' 2>&1 ) || true
    if echo "$out" | grep -q "^$service|$name|"; then
      echo "ok: $service:$name fires"
    else
      echo "FAIL $service:$name did not fire. Output:"; echo "$out"
      failures=$((failures + 1))
    fi
  done
  if [ $failures -gt 0 ]; then exit 1; fi
  echo "selftest passed"
}

if ! docker compose -f infra/docker-compose.yml --env-file .env exec -T postgres true >/dev/null 2>&1; then
  echo "Postgres is not running (make up)"; exit 2
fi
case "${1:-}" in
  --selftest) selftest ;;
  "") check ;;
  *) echo "usage: $0 [--selftest]"; exit 2 ;;
esac
