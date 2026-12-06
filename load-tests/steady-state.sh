#!/usr/bin/env bash
# Steady state: restock the 8 SKUs, warm up, run load-tests/steady-state.js, then report per stage from the
# order database: accepted orders, placed → CONFIRMED p50/p95/p99 (server clock) and how many reached CONFIRMED.
#   load-tests/steady-state.sh                    RATES=5,10,20,30 STAGE=45
set -euo pipefail
cd "$(dirname "$0")/.."
[ -f .env ] && { set -a; . ./.env; set +a; }
PGUSER="${POSTGRES_USER:-quickcart}"
STORE=01954a5e-0000-7000-8000-000000000001
RATES=${RATES:-5,10,20,30}; STAGE=${STAGE:-45}
KEYCLOAK=${KEYCLOAK:-http://localhost:8180/realms/quickcart}
OUT=${OUT:-load-tests/results}; mkdir -p "$OUT"
sql() { docker compose -f infra/docker-compose.yml --env-file .env exec -T postgres \
  psql -X -q -v ON_ERROR_STOP=1 -U "$PGUSER" -d "$1" -At -F ' ' -c "$2"; }
token() { curl -sS -m 10 -X POST "$KEYCLOAK/protocol/openid-connect/token" -d grant_type=password -d client_id=quickcart-loadtest \
  --data-urlencode "client_secret=$LOADTEST_CLIENT_SECRET" -d "username=$1" --data-urlencode "password=$SEED_USER_PASSWORD" | jq -er .access_token; }

admin=$(token admin1)
for sku in BEV-003 STAPLE-007 DAIRY-004 FRUIT-004 VEG-002 VEG-004 STAPLE-008 HOME-003; do
  avail=$(sql inventory_db "select on_hand - reserved from store_product where store_id = '$STORE' and sku = '$sku'")
  [ "$avail" -lt 5000 ] && curl -sS -f -m 10 -X POST "localhost:8082/admin/stores/$STORE/stock" -H "Authorization: Bearer $admin" \
    -H 'Content-Type: application/json' -d "{\"sku\":\"$sku\",\"delta\":$((5000 - avail))}" >/dev/null
done
echo "restocked 8 SKUs to 5,000 available"

t=$(token customer1); ok=0   # warm-up (B32), same rule as flash-sale.sh
for _ in $(seq 1 60); do
  code=$(curl -sS -o /dev/null -w '%{http_code}' -m 10 -X POST localhost:8080/api/orders -H "Authorization: Bearer $t" \
    -H 'Content-Type: application/json' -H "Idempotency-Key: $(uuidgen)" \
    -d '{"dropoff":{"lat":17.445,"lng":78.352},"items":[{"sku":"BEV-003","quantity":1}],"paymentMethodToken":"tok_visa"}' || true)
  case "$code" in 202 | 409) ok=$((ok + 1)) ;; *) ok=0 ;; esac
  [ "$ok" -ge 5 ] && break; sleep 1
done
[ "$ok" -ge 5 ] || { echo "order path not healthy after warm-up" >&2; exit 2; }

RUN_START=$(sql order_db "select now()")
set +e
k6 run --summary-export "$OUT/steady-state-summary.json" load-tests/steady-state.js 2>&1 | grep -v 'level=warning' | tee "$OUT/steady-state-k6.txt"
set -e
# Per-stage acceptance and POST latency are in k6's summary (tagged by stage). From the database: every order of
# this run (shopper* customers, the 8 SKUs, after RUN_START) and its placed → CONFIRMED time on the server clock.
sleep 20   # let the last sagas reach CONFIRMED
echo
echo "accepted  confirmed  placed->CONFIRMED ms p50 / p95 / p99 (server clock, whole run)"
sql order_db "with o as (select id, created_at from orders where customer_id like '01954a5e-4000-%' and created_at >= '$RUN_START'),
  c as (select extract(epoch from h.created_at - o.created_at) * 1000 as ms from o
        join order_status_history h on h.order_id = o.id and h.to_status = 'CONFIRMED')
  select (select count(*) from o), (select count(*) from c),
    round(percentile_cont(0.5) within group (order by ms)) || ' / ' || round(percentile_cont(0.95) within group (order by ms))
    || ' / ' || round(percentile_cont(0.99) within group (order by ms)) from c"
# Per stage (orders are assigned to the stage they were placed in) and per saga hop: where the time goes.
#   placed -> STOCK_RESERVED   order outbox -> inventory -> inventory outbox -> order
#   STOCK_RESERVED -> CONFIRMED order outbox -> payment -> PSP (HTTP + webhook) -> payment outbox -> order
echo
echo "stage  accepted  placed->RESERVED p50/p95  RESERVED->CONFIRMED p50/p95  placed->CONFIRMED p50/p95/p99 (ms)"
sql order_db "with run as (select id, created_at from orders where customer_id like '01954a5e-4000-%' and created_at >= '$RUN_START'),
  o as (select id, created_at,   -- stage clock starts at the first order (k6 logs 1,000 shoppers in before that)
      floor(extract(epoch from created_at - (select min(created_at) from run)) / $STAGE)::int as stage from run),
  t as (select o.stage,
      extract(epoch from r.created_at - o.created_at) * 1000 as reserve_ms,
      extract(epoch from c.created_at - r.created_at) * 1000 as pay_ms,
      extract(epoch from c.created_at - o.created_at) * 1000 as total_ms
    from o join order_status_history r on r.order_id = o.id and r.to_status = 'STOCK_RESERVED'
           join order_status_history c on c.order_id = o.id and c.to_status = 'CONFIRMED'),
  rates as (select ordinality - 1 as stage, rate from unnest(string_to_array('$RATES', ',')) with ordinality as rate)
  select coalesce(rates.rate || '/s', 'tail'), (select count(*) from o where o.stage = t.stage),
    round(percentile_cont(0.5) within group (order by reserve_ms)) || '/' || round(percentile_cont(0.95) within group (order by reserve_ms)),
    round(percentile_cont(0.5) within group (order by pay_ms)) || '/' || round(percentile_cont(0.95) within group (order by pay_ms)),
    round(percentile_cont(0.5) within group (order by total_ms)) || '/' || round(percentile_cont(0.95) within group (order by total_ms))
      || '/' || round(percentile_cont(0.99) within group (order by total_ms))
  from t left join rates on rates.stage = t.stage group by t.stage, rates.rate order by t.stage"
