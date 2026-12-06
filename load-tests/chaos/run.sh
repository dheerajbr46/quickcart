#!/usr/bin/env bash
# Chaos scenarios C1–C6 (docs/06-testing-load-chaos.md) against the compose stack (`make up-all`).
#   load-tests/chaos/run.sh C1        one scenario       load-tests/chaos/run.sh all
# Each: background load (RATE orders/s for DURATION s via load-tests/steady-state.js), inject the fault, wait until
# every order of the run is terminal and every outbox is drained (SETTLE_MAX s), then `check-invariants` and the
# outcome mix. Transcript: load-tests/results/chaos-<id>.txt. Exit 1 if an invariant is violated or it never settles.
set -uo pipefail
cd "$(dirname "$0")/../.."
[ -f .env ] && { set -a; . ./.env; set +a; }
PGUSER="${POSTGRES_USER:-quickcart}"
RATE=${RATE:-3}; DURATION=${DURATION:-60}; SETTLE_MAX=${SETTLE_MAX:-600}
OUT=load-tests/results; mkdir -p "$OUT"
C() { docker compose -f infra/docker-compose.yml --env-file .env "$@"; }
sql() { C exec -T postgres psql -X -q -U "$PGUSER" -d "$1" -At -F ' ' -c "$2"; }
say() { echo "[$(date -u +%T)] $*"; }
psp_chaos() { curl -sS -f -m 5 -X POST localhost:8090/admin/chaos -H 'Content-Type: application/json' -d "$1" >/dev/null; }
PSP_CALM='{"declineRate":0,"errorRate":0,"timeoutRate":0,"latencyMinMs":0,"latencyMaxMs":0,"duplicateWebhookRate":0,"webhookDelayMs":200,"dropSettlementRate":0}'
token() { curl -sS -m 10 -X POST localhost:8180/realms/quickcart/protocol/openid-connect/token -d grant_type=password \
  -d client_id=quickcart-loadtest --data-urlencode "client_secret=$LOADTEST_CLIENT_SECRET" -d "username=$1" \
  --data-urlencode "password=$SEED_USER_PASSWORD" | jq -er .access_token; }

start_load() {   # background k6; LOAD_PID
  RATES=$RATE STAGE=$DURATION k6 run -q --summary-mode disabled load-tests/steady-state.js >"$OUT/chaos-k6.log" 2>&1 &
  LOAD_PID=$!
  sleep 15   # setup(): 1,000 logins
}

settle() {   # every order since START terminal and outboxes empty
  local t=0 nt ob
  while :; do
    nt=$(sql order_db "select count(*) from orders where created_at >= '$START' and status not in ('DELIVERED','CANCELLED')")
    ob=0; for db in order_db inventory_db payment_db dispatch_db; do ob=$((ob + $(sql $db "select count(*) from outbox where published_at is null"))); done
    [ "$nt" = 0 ] && [ "$ob" = 0 ] && { say "settled after ${t}s"; return 0; }
    [ $t -ge "$SETTLE_MAX" ] && { say "NOT settled after ${t}s: $nt orders non-terminal, $ob unpublished"; return 1; }
    [ $((t % 60)) = 0 ] && say "waiting: $nt orders non-terminal, $ob unpublished"
    sleep 10; t=$((t + 10))
  done
}

verdict() {
  local settled=$1 inv
  echo "outcomes of this run's orders:"
  sql order_db "select coalesce(cancel_reason, status), count(*) from orders where created_at >= '$START' group by 1 order by 2 desc" | sed 's/^/  /'
  sql payment_db "select 'ledger debits=' || coalesce(sum(amount_minor) filter (where direction = 'DEBIT'), 0)
    || ' credits=' || coalesce(sum(amount_minor) filter (where direction = 'CREDIT'), 0) from ledger_line" | sed 's/^/  /'
  load-tests/check-invariants.sh > "$OUT/chaos-invariants.txt" 2>&1; inv=$?
  if [ "$inv" -gt 1 ]; then echo "invariant checker could not run (exit $inv):"; tail -5 "$OUT/chaos-invariants.txt"; return 1; fi
  # B27 and the two B39 orders are known, older violations; anything else is new.
  grep -v -E "b1ba19ff-c629|01a2490d-8ff5|01a2490d-be21" "$OUT/chaos-invariants.txt" | grep -E "^[a-z_]+ \| " > "$OUT/chaos-new-violations.txt"
  if [ -s "$OUT/chaos-new-violations.txt" ]; then echo "NEW INVARIANT VIOLATIONS:"; cat "$OUT/chaos-new-violations.txt"; return 1; fi
  echo "invariants: hold (only the known B27/B39 rows, if any)"
  [ "$settled" = 0 ] || return 1
}

wait_healthy() { for _ in $(seq 1 90); do [ "$(docker inspect -f '{{.State.Health.Status}}' "$1" 2>/dev/null)" = healthy ] && return 0; sleep 2; done; return 1; }

C1() {   # kill payment-service for 60 s mid-load
  start_load; say "kill payment-service"; docker kill quickcart-payment-service-1 >/dev/null
  sleep 60; say "start payment-service"; docker start quickcart-payment-service-1 >/dev/null; wait_healthy quickcart-payment-service-1
  wait $LOAD_PID
}
C2() {   # PSP slow and failing: 30 % timeouts, 10 % errors, 200–1500 ms latency
  psp_chaos '{"declineRate":0,"errorRate":0.1,"timeoutRate":0.3,"latencyMinMs":200,"latencyMaxMs":1500,"duplicateWebhookRate":0,"webhookDelayMs":200,"dropSettlementRate":0}'
  say "PSP chaos on"; start_load; wait $LOAD_PID; psp_chaos "$PSP_CALM"; say "PSP chaos off"
  curl -s localhost:8083/actuator/prometheus 2>/dev/null | grep -E '^resilience4j_circuitbreaker_state\{.*psp.*\} 1' | sed 's/^/  breaker now: /' || true
}
C3() {   # duplicate webhooks + a consumer restarted mid-batch
  psp_chaos '{"declineRate":0,"errorRate":0,"timeoutRate":0,"latencyMinMs":0,"latencyMaxMs":0,"duplicateWebhookRate":0.5,"webhookDelayMs":200,"dropSettlementRate":0}'
  start_load; sleep 20; say "restart payment-service (consumer mid-batch)"; docker restart -t 0 quickcart-payment-service-1 >/dev/null
  wait_healthy quickcart-payment-service-1; wait $LOAD_PID; psp_chaos "$PSP_CALM"
  echo "  captures with more than one journal entry: $(sql payment_db "select count(*) from (select payment_id from journal_entry group by payment_id having count(*) > 1) d")"
}
C4() {   # Postgres stalls (substitute for toxiproxy latency, see docs/results.md): 3 × 8 s freezes
  start_load
  for i in 1 2 3; do sleep 12; say "freeze postgres 8s ($i/3)"; docker pause quickcart-postgres-1 >/dev/null; sleep 8; docker unpause quickcart-postgres-1 >/dev/null; done
  wait $LOAD_PID
}
C5() {   # two order-service instances, kill one mid-saga
  say "start a second order-service instance"
  C --profile apps run -d --no-deps --use-aliases --name quickcart-order-service-2 order-service >/dev/null
  wait_healthy quickcart-order-service-2 || { say "second instance not healthy"; return 1; }
  sleep 30   # rebalance (partitions split between the two) and let the second JVM's start-up CPU settle
  start_load; sleep 20; say "kill order-service-1"; docker kill quickcart-order-service-1 >/dev/null
  wait $LOAD_PID; sleep 30
  say "restart order-service-1, remove instance 2"; docker start quickcart-order-service-1 >/dev/null; wait_healthy quickcart-order-service-1
  docker rm -f quickcart-order-service-2 >/dev/null
}
C6() {   # PSP drops 2 % of settlement lines; reconciliation must flag them
  local today ops before after
  today=$(date -u +%F); ops=$(token ops1)
  before=$(curl -sS -m 30 -X POST "localhost:8083/admin/reconciliation?date=$today" -H "Authorization: Bearer $ops" | jq -c '{matched, discrepancies: (.discrepancies|length)}')
  psp_chaos '{"declineRate":0,"errorRate":0,"timeoutRate":0,"latencyMinMs":0,"latencyMaxMs":0,"duplicateWebhookRate":0,"webhookDelayMs":200,"dropSettlementRate":0.5}'
  after=$(curl -sS -m 30 -X POST "localhost:8083/admin/reconciliation?date=$today" -H "Authorization: Bearer $ops")
  psp_chaos "$PSP_CALM"
  echo "  before (drop 0 %):  $before"
  echo "  after (drop 50 %):  $(jq -c '{matched, byKind: ([.discrepancies[].kind] | group_by(.) | map({(.[0]): length}) | add)}' <<<"$after")"
  echo "  (50 % instead of docs' 2 %: on a few hundred captures 2 % may drop none; the mechanism is the same."
  echo "   'before' can be non-zero: mock-psp keeps captures in memory, so captures from before its last restart are"
  echo "   correctly reported MISSING_IN_PSP.)"
  [ "$(jq '[.discrepancies[] | select(.kind == "MISSING_IN_PSP")] | length' <<<"$after")" -gt 0 ]
}

run_one() {
  local id=$1 settled rc
  {
    echo "=== $id  $(date -u +%FT%TZ)  rate=${RATE}/s duration=${DURATION}s"
    START=$(sql order_db "select now()")
    if [ "$id" = C6 ]; then C6; rc=$?; verdict 0 || rc=1; echo "RESULT $id: $([ $rc = 0 ] && echo PASS || echo FAIL)"; return $rc; fi
    "$id"; settle; settled=$?
    n=$(sql order_db "select count(*) from orders where created_at >= '$START'")
    [ "$n" -gt 0 ] || { echo "no orders were placed: the load did not run (see $OUT/chaos-k6.log)"; settled=1; }
    verdict $settled; rc=$?
    echo "RESULT $id: $([ $rc = 0 ] && echo PASS || echo FAIL)"
    return $rc
  } 2>&1 | tee "$OUT/chaos-$id.txt"
  return "${PIPESTATUS[0]}"
}

case "${1:-}" in
  C1|C2|C3|C4|C5|C6) run_one "$1" ;;
  all) rc=0; for c in C1 C2 C3 C4 C5 C6; do run_one $c || rc=1; done; exit $rc ;;
  *) echo "usage: $0 C1..C6|all" >&2; exit 2 ;;
esac
