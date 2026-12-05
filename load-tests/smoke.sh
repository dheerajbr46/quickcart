#!/usr/bin/env bash
# End-to-end smoke: logs in to Keycloak as a seed customer, places one order through the gateway and follows it
# until it reaches a terminal status. Exit 0 if that is $EXPECT (default DELIVERED), 1 otherwise or after $TIMEOUT
# seconds. Needs `make up` and `make apps`.
#   load-tests/smoke.sh                                   happy path
#   TOKEN=tok_decline EXPECT=CANCELLED load-tests/smoke.sh   payment declined -> compensation
set -euo pipefail

cd "$(dirname "$0")/.."
[ -f .env ] && { set -a; . ./.env; set +a; }   # SEED_USER_PASSWORD, LOADTEST_CLIENT_SECRET
API=${API:-http://localhost:8080/api}
KEYCLOAK=${KEYCLOAK:-http://localhost:8180/realms/quickcart}
CUSTOMER=${CUSTOMER:-customer1}
TIMEOUT=${TIMEOUT:-120}
TOKEN=${TOKEN:-tok_visa}               # tok_decline makes mock-psp decline: the cancel path
EXPECT=${EXPECT:-DELIVERED}
# ~650 m from the Gachibowli store
BODY=$(jq -nc --arg token "$TOKEN" '{dropoff: {lat: 17.4450, lng: 78.3520},
  items: [{sku: "DAIRY-001", quantity: 2}, {sku: "SNACK-001", quantity: 1}], paymentMethodToken: $token}')

# Password grant on the confidential load-test client (local only; a real app would use PKCE).
ACCESS=$(curl -sS -m 10 -X POST "$KEYCLOAK/protocol/openid-connect/token" -d grant_type=password \
  -d client_id=quickcart-loadtest --data-urlencode "client_secret=$LOADTEST_CLIENT_SECRET" \
  -d "username=$CUSTOMER" --data-urlencode "password=$SEED_USER_PASSWORD" | jq -r '.access_token // empty')
if [ -z "$ACCESS" ]; then echo "Keycloak login as $CUSTOMER failed (is the realm imported? .env values?)" >&2; exit 1; fi
AUTH="Authorization: Bearer $ACCESS"

response=$(curl -sS -m 10 -w '\n%{http_code}' -X POST "$API/orders" \
  -H 'Content-Type: application/json' -H "$AUTH" -H "Idempotency-Key: $(uuidgen)" -d "$BODY")
code=$(tail -n1 <<<"$response")
json=$(sed '$d' <<<"$response")
if [ "$code" != 202 ]; then echo "POST /orders -> $code $json" >&2; exit 1; fi
id=$(jq -r .orderId <<<"$json")
echo "order $id accepted"

start=$SECONDS
last=""
while :; do
  view=$(curl -sS -m 10 "$API/orders/$id" -H "$AUTH")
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
