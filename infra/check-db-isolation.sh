#!/usr/bin/env bash
# Regression check for database-per-service isolation (infra/postgres/init.sql). Postgres lets every role
# connect to every database by default; init.sql revokes that. Each service user must reach its own database
# and none of the other three. Needs `make up`.
set -euo pipefail
cd "$(dirname "$0")/.."
SERVICES=(order inventory payment dispatch)
failures=0
for user in "${SERVICES[@]}"; do
  for db in "${SERVICES[@]}"; do
    if docker compose -f infra/docker-compose.yml --env-file .env exec -T -e PGPASSWORD="${user}_svc" postgres \
         psql -h localhost -U "${user}_svc" -d "${db}_db" -tAc 'select 1' >/dev/null 2>&1; then
      result=allowed
    else
      result=denied
    fi
    expected=$([ "$user" = "$db" ] && echo allowed || echo denied)
    if [ "$result" != "$expected" ]; then
      echo "FAIL ${user}_svc -> ${db}_db: $result (expected $expected)"
      failures=$((failures + 1))
    fi
  done
done
if [ $failures -gt 0 ]; then exit 1; fi
echo "ok: each of ${#SERVICES[@]} service users reaches only its own database (16 combinations checked)"
