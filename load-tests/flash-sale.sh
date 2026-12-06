#!/usr/bin/env bash
# Flash sale, end to end: reset FLASH-001 at Gachibowli to exactly 100 available, warm the order path up (B32),
# run load-tests/flash-sale.js, wait until every flash order has left PENDING, then judge from the databases.
#   load-tests/flash-sale.sh                 2,000 buyers   (VUS=5000 load-tests/flash-sale.sh for more)
# Exit 0 only if exactly min(100, accepted) units were taken, none oversold, and k6's thresholds held.
# Needs the stack up (make up + make apps, or make up-all) and k6.
set -euo pipefail
cd "$(dirname "$0")/.."
[ -f .env ] && { set -a; . ./.env; set +a; }
PGUSER="${POSTGRES_USER:-quickcart}"
STORE=01954a5e-0000-7000-8000-000000000001     # QuickCart Gachibowli
UNITS=100
KEYCLOAK=${KEYCLOAK:-http://localhost:8180/realms/quickcart}
INVENTORY=${INVENTORY:-http://localhost:8082}   # /admin is not exposed through the gateway
OUT=${OUT:-load-tests/results}
mkdir -p "$OUT"

sql() {   # sql <database> <query>: unaligned, no headers
  docker compose -f infra/docker-compose.yml --env-file .env exec -T postgres \
    psql -X -q -v ON_ERROR_STOP=1 -U "$PGUSER" -d "$1" -At -F ' ' -c "$2"
}
token() {
  curl -sS -m 10 -X POST "$KEYCLOAK/protocol/openid-connect/token" -d grant_type=password -d client_id=quickcart-loadtest \
    --data-urlencode "client_secret=$LOADTEST_CLIENT_SECRET" -d "username=$1" --data-urlencode "password=$SEED_USER_PASSWORD" \
    | jq -er .access_token
}

# 1. Exactly 100 available. Units still reserved by earlier, unfinished orders stay out of the count (baseline).
read -r on_hand reserved < <(sql inventory_db "select on_hand, reserved from store_product where store_id = '$STORE' and sku = 'FLASH-001'")
delta=$((UNITS - (on_hand - reserved)))
if [ "$delta" != 0 ]; then
  curl -sS -f -m 10 -X POST "$INVENTORY/admin/stores/$STORE/stock" -H "Authorization: Bearer $(token admin1)" \
    -H 'Content-Type: application/json' -d "{\"sku\":\"FLASH-001\",\"delta\":$delta}" >/dev/null
fi
read -r on_hand0 reserved0 < <(sql inventory_db "select on_hand, reserved from store_product where store_id = '$STORE' and sku = 'FLASH-001'")
echo "FLASH-001 at Gachibowli: $((on_hand0 - reserved0)) available (on hand $on_hand0, reserved by earlier orders $reserved0)"

# 2. Warm-up (B32): a cold JVM answers its first calls slowly enough to miss order→inventory's 500ms budget and
#    open the breaker, so a burst on a just-started stack measures JIT, not the design. One order at a time until
#    5 in a row get an answer from the whole path (each customer stays far below the gateway's per-user limit).
t=$(token customer1)
ok=0
for i in $(seq 1 60); do
  code=$(curl -sS -o /dev/null -w '%{http_code}' -m 10 -X POST "${API:-http://localhost:8080/api}/orders" \
    -H "Authorization: Bearer $t" -H 'Content-Type: application/json' -H "Idempotency-Key: $(uuidgen)" \
    -d '{"dropoff":{"lat":17.445,"lng":78.352},"items":[{"sku":"SNACK-001","quantity":1}],"paymentMethodToken":"tok_visa"}' || true)
  case "$code" in 202 | 409) ok=$((ok + 1)) ;; *) ok=0 ;; esac   # 409 OUT_OF_STOCK: inventory answered too
  [ "$ok" -ge 5 ] && break
  sleep 1
done
if [ "$ok" -lt 5 ]; then echo "order path not healthy after warm-up (last answer $code)" >&2; exit 2; fi
echo "warmed up after $i orders of SNACK-001"

# 3. The sale.
START=$(sql order_db "select now()")
set +e   # a failed k6 threshold must still reach the verdict below
k6 run --summary-export "$OUT/flash-sale-summary.json" load-tests/flash-sale.js 2>&1 | tee "$OUT/flash-sale-k6.txt"
k6_exit=${PIPESTATUS[0]}
set -e

# 4. Wait until no flash order is still PENDING (the reservation outcome is asynchronous).
FLASH="created_at >= '$START' and items @> '[{\"sku\":\"FLASH-001\"}]'"
for _ in $(seq 1 120); do
  pending=$(sql order_db "select count(*) from orders where $FLASH and status = 'PENDING'")
  [ "$pending" = 0 ] && break
  sleep 1
done

# 5. Verdict.
echo
echo "== orders (order_db) =="
sql order_db "select coalesce(cancel_reason, status) as outcome, count(*) from orders where $FLASH group by 1 order by 2 desc"
echo "== time from PENDING to the reservation outcome, ms (order_status_history; server clock) =="
sql order_db "with o as (select id, created_at from orders where $FLASH),
  first_move as (select h.order_id, min(h.created_at) as at from order_status_history h join o on o.id = h.order_id
                 where h.from_status = 'PENDING' group by h.order_id)
  select 'p50 ' || round(percentile_cont(0.5) within group (order by ms)) || '  p95 ' || round(percentile_cont(0.95) within group (order by ms))
      || '  p99 ' || round(percentile_cont(0.99) within group (order by ms)) || '  max ' || round(max(ms))
  from (select extract(epoch from f.at - o.created_at) * 1000 as ms from o join first_move f on f.order_id = o.id) x"
echo "== all settled after (s, from the first flash order) =="
sql order_db "select round(extract(epoch from max(h.created_at) - min(o.created_at))::numeric, 1)
  from (select id, created_at from orders where $FLASH) o
  join order_status_history h on h.order_id = o.id and h.from_status = 'PENDING'"
read -r on_hand_now reserved_now < <(sql inventory_db "select on_hand, reserved from store_product where store_id = '$STORE' and sku = 'FLASH-001'")
taken=$(( (on_hand0 - on_hand_now) + (reserved_now - reserved0) ))
holds=$(sql inventory_db "select count(*) from reservation r join reservation_line l on l.reservation_id = r.id
  where l.sku = 'FLASH-001' and r.store_id = '$STORE' and r.created_at >= '$START' and r.status in ('HELD','CONFIRMED','COMMITTED')")
accepted=$(sql order_db "select count(*) from orders where $FLASH")
expected=$(( accepted < UNITS ? accepted : UNITS ))
echo "== stock (inventory_db) =="
echo "on_hand $on_hand_now  reserved $reserved_now  units taken $taken  live reservations $holds  orders accepted $accepted"

verdict=0
[ "$taken" -le "$UNITS" ] || { echo "OVERSOLD: $taken units taken of $UNITS" >&2; verdict=1; }
[ "$taken" = "$expected" ] || { echo "expected $expected units taken, got $taken" >&2; verdict=1; }
[ "$holds" = "$taken" ] || { echo "live reservations ($holds) != units taken ($taken)" >&2; verdict=1; }
[ "$k6_exit" = 0 ] || { echo "k6 thresholds failed (exit $k6_exit)" >&2; verdict=1; }
[ "$verdict" = 0 ] && echo "PASS: exactly $taken of $UNITS units sold to $accepted accepted orders, zero oversell"
exit $verdict
