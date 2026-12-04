-- Runs once on first container start (empty volume). `make reset` to re-run.
-- Local-only credentials; real values come from .env in non-local setups.
CREATE USER order_svc     WITH PASSWORD 'order_svc';
CREATE USER inventory_svc WITH PASSWORD 'inventory_svc';
CREATE USER payment_svc   WITH PASSWORD 'payment_svc';
CREATE USER dispatch_svc  WITH PASSWORD 'dispatch_svc';

CREATE DATABASE order_db     OWNER order_svc;
CREATE DATABASE inventory_db OWNER inventory_svc;
CREATE DATABASE payment_db   OWNER payment_svc;
CREATE DATABASE dispatch_db  OWNER dispatch_svc;

-- By default every role may connect to every database. Remove that so a service can only reach its own.
REVOKE CONNECT ON DATABASE order_db     FROM PUBLIC;
REVOKE CONNECT ON DATABASE inventory_db FROM PUBLIC;
REVOKE CONNECT ON DATABASE payment_db   FROM PUBLIC;
REVOKE CONNECT ON DATABASE dispatch_db  FROM PUBLIC;
