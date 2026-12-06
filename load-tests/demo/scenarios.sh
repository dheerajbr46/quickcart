#!/usr/bin/env bash
# Recorded demo of the happy path and the API-level negative scenarios, through the gateway, as a customer would see
# them. Each prints what was sent, the HTTP status, the ProblemDetail `code` and, for accepted orders, the server-side
# status history. Infrastructure failures (service killed, PSP down, duplicate webhooks, reconciliation) are in
# load-tests/chaos/run.sh. Needs `make up-all`.
#   load-tests/demo/scenarios.sh | tee docs/demo/scenarios.txt
set -uo pipefail
cd "$(dirname "$0")/../.."
[ -f .env ] && { set -a; . ./.env; set +a; }
API=http://localhost:8080/api
KC=http://localhost:8180/realms/quickcart/protocol/openid-connect/token
token() { curl -sS -m 10 -X POST "$KC" -d grant_type=password -d client_id=quickcart-loadtest \
  --data-urlencode "client_secret=$LOADTEST_CLIENT_SECRET" -d "username=$1" \
  --data-urlencode "password=$SEED_USER_PASSWORD" | jq -er .access_token; }
h() { echo; echo "## $*"; }
NEAR='{"lat":17.445,"lng":78.352}'
body() { jq -nc --argjson d "${3:-$NEAR}" --arg sku "$1" --argjson q "$2" --arg t "${4:-tok_visa}" \
  '{dropoff:$d, items:[{sku:$sku, quantity:$q}], paymentMethodToken:$t}'; }
# post TOKEN KEY BODY -> prints "HTTP <code> <problem code or orderId>", sets ORDER
post() {
  local r code json
  r=$(curl -sS -m 15 -w '\n%{http_code}' -X POST "$API/orders" -H 'Content-Type: application/json' \
    ${1:+-H "Authorization: Bearer $1"} -H "Idempotency-Key: $2" -d "$3")
  code=$(tail -n1 <<<"$r"); json=$(sed '$d' <<<"$r")
  ORDER=$(jq -r '.orderId // empty' <<<"$json" 2>/dev/null)
  echo "  POST /orders -> HTTP $code  $(jq -c 'if .orderId then {orderId, status} else {code, detail} end' <<<"$json" 2>/dev/null || echo "$json" | head -c 160)"
}
follow() {   # wait for a terminal status, print the server-side history
  local v s
  for _ in $(seq 1 120); do
    v=$(curl -sS -m 10 "$API/orders/$1" -H "Authorization: Bearer $2"); s=$(jq -r .status <<<"$v")
    case "$s" in DELIVERED | CANCELLED) break ;; esac; sleep 1
  done
  jq -r '.history[] | "    \(.at)  \(.fromStatus // "-") -> \(.toStatus)\(if .reason then "  (" + .reason + ")" else "" end)"' <<<"$v"
}

echo "# QuickCart scenarios — $(date -u +%FT%TZ)"
c1=$(token customer1); c2=$(token customer2); r1=$(token rider1)

h "1. Happy path: 2 items, card OK -> DELIVERED (saga + rider simulator)"
post "$c1" "$(uuidgen)" "$(body DAIRY-001 1)"; follow "$ORDER" "$c1"

h "2. Payment declined -> stock released, CANCELLED (PAYMENT_DECLINED)"
post "$c1" "$(uuidgen)" "$(body DAIRY-001 1 "$NEAR" tok_decline)"; follow "$ORDER" "$c1"

h "3. Out of stock: SNACK-001 has 0 left -> 409 OUT_OF_STOCK up front (availability pre-check; a race lost after the 202 is cancelled STOCK_UNAVAILABLE by the saga, see the flash sale)"
post "$c1" "$(uuidgen)" "$(body SNACK-001 1)"; [ -n "$ORDER" ] && follow "$ORDER" "$c1"

h "3b. Quantity above the per-item cap (10) -> 400"
post "$c1" "$(uuidgen)" "$(body DAIRY-001 11)"

h "4. Unknown SKU"
post "$c1" "$(uuidgen)" "$(body NOPE-999 1)"; [ -n "$ORDER" ] && follow "$ORDER" "$c1"

h "5. Drop-off outside every store's radius (Mumbai)"
post "$c1" "$(uuidgen)" "$(body DAIRY-001 1 '{"lat":19.076,"lng":72.877}')"; [ -n "$ORDER" ] && follow "$ORDER" "$c1"

h "6. Validation: no items -> 400"
post "$c1" "$(uuidgen)" '{"dropoff":{"lat":17.445,"lng":78.352},"items":[],"paymentMethodToken":"tok_visa"}'

h "7. Idempotent retry: same key twice -> same order, one charge; same key + different body -> rejected"
k=$(uuidgen); post "$c1" "$k" "$(body SNACK-002 1)"; first=$ORDER
post "$c1" "$k" "$(body SNACK-002 1)"; echo "  same orderId both times: $([ "$first" = "$ORDER" ] && echo yes || echo NO)"
post "$c1" "$k" "$(body SNACK-002 2)"

h "8. No token -> 401"
post "" "$(uuidgen)" "$(body DAIRY-001 1)"

h "9. Rider token placing an order -> 403"
post "$r1" "$(uuidgen)" "$(body DAIRY-001 1)"

h "10. Another customer's order -> 404 (no existence leak)"
echo "  GET /orders/$first as customer2 -> HTTP $(curl -sS -o /dev/null -w '%{http_code}' "$API/orders/$first" -H "Authorization: Bearer $c2")"

h "11. Rate limit: 15 orders in a burst by one customer (5/s, burst 10) -> 429 + Retry-After"
for i in $(seq 1 15); do
  curl -sS -o /dev/null -D - -m 10 -X POST "$API/orders" -H "Authorization: Bearer $c2" -H 'Content-Type: application/json' \
    -H "Idempotency-Key: $(uuidgen)" -d "$(body SNACK-002 1)" | awk 'NR==1{c=$2} tolower($1)=="retry-after:"{r=$2} END{printf "%s%s ", c, (r ? "(retry-after " r+0 ")" : "")}' &
done; wait; echo
echo
echo "# done"
