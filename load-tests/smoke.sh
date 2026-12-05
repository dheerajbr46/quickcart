#!/usr/bin/env bash
# End-to-end smoke: places one order through order-service and follows it until it reaches a terminal
# status. Exit 0 if that is $EXPECT (default DELIVERED), 1 otherwise or after $TIMEOUT seconds.
# Needs `make up` and `make apps` (all six apps running).
#   load-tests/smoke.sh                                   happy path
#   TOKEN=tok_decline EXPECT=CANCELLED load-tests/smoke.sh   payment declined -> compensation
set -euo pipefail

ORDER_URL=${ORDER_URL:-http://localhost:8081}
CUSTOMER=${CUSTOMER:-smoke-customer}
TIMEOUT=${TIMEOUT:-120}
TOKEN=${TOKEN:-tok_visa}               # tok_decline makes mock-psp decline: the cancel path
EXPECT=${EXPECT:-DELIVERED}
# ~650 m from the Gachibowli store
BODY=$(jq -nc --arg token "$TOKEN" '{dropoff: {lat: 17.4450, lng: 78.3520},
  items: [{sku: "DAIRY-001", quantity: 2}, {sku: "SNACK-001", quantity: 1}], paymentMethodToken: $token}')

response=$(curl -sS -m 10 -w '\n%{http_code}' -X POST "$ORDER_URL/orders" \
  -H 'Content-Type: application/json' -H "X-Customer-Id: $CUSTOMER" -H "Idempotency-Key: $(uuidgen)" -d "$BODY")
code=$(tail -n1 <<<"$response")
json=$(sed '$d' <<<"$response")
if [ "$code" != 202 ]; then echo "POST /orders -> $code $json" >&2; exit 1; fi
id=$(jq -r .orderId <<<"$json")
echo "order $id accepted"

start=$SECONDS
last=""
while :; do
  view=$(curl -sS -m 10 "$ORDER_URL/orders/$id" -H "X-Customer-Id: $CUSTOMER")
  status=$(jq -r .status <<<"$view")
  if [ "$status" != "$last" ]; then printf '  %3ss  %s\n' $((SECONDS - start)) "$status"; last=$status; fi
  case "$status" in DELIVERED | CANCELLED) break ;; esac
  if [ $((SECONDS - start)) -ge "$TIMEOUT" ]; then echo "timed out after ${TIMEOUT}s in $status" >&2; break; fi
  sleep 1
done

# Polling can miss short-lived states; the server-side history is the authoritative timeline.
echo "status history (server time):"
jq -r '.history[] | "  \(.at)  \(.fromStatus // "-") -> \(.toStatus)\(if .reason then "  (" + .reason + ")" else "" end)"' <<<"$view"
jq -r '"took \((.history[-1].at | sub("\\.[0-9]+Z$"; "Z") | fromdate) - (.history[0].at | sub("\\.[0-9]+Z$"; "Z") | fromdate))s placed -> \(.status) (server clock, whole seconds)"' <<<"$view"
jq -r '"total \(.totalMinor) \(.currency) minor units = items \(.itemsSubtotalMinor) + delivery \(.deliveryFeeMinor); rider \(.riderId)"' <<<"$view"
[ "$status" = "$EXPECT" ]
