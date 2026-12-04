# payment-service (:8083, db `payment_db`)

## Responsibilities
Authorize / capture / void through the PSP (mock-psp), keep a double-entry ledger, reconcile
daily against the PSP settlement report. This is the service closest to Dheeraj's HP billing
experience — it should be the most polished.

## Schema
```sql
create table payment (
  id uuid primary key, order_id uuid not null unique,
  customer_id text not null, store_id uuid not null,
  amount_minor bigint not null, items_subtotal_minor bigint not null, delivery_fee_minor bigint not null,
  currency text not null,
  status text not null,  -- AUTH_PENDING | AUTH_UNKNOWN | AUTHORIZED | AUTH_FAILED | CAPTURE_PENDING | CAPTURED | VOID_PENDING | VOIDED
  psp_reference text, failure_reason text,
  version bigint not null default 0,
  created_at timestamptz not null default now(), updated_at timestamptz not null default now()
);
create table payment_attempt (           -- every PSP call, for audit + debugging
  id uuid primary key, payment_id uuid references payment(id), operation text, -- AUTHORIZE|CAPTURE|VOID
  idempotency_key text not null unique, http_status int, outcome text, latency_ms int,
  created_at timestamptz not null default now()
);
create table psp_webhook_event (         -- dedupe PSP webhooks
  psp_event_id text primary key, payload jsonb not null, received_at timestamptz not null default now()
);
create table ledger_account (
  code text primary key,                 -- PSP_CLEARING, PLATFORM_COMMISSION, DELIVERY_FEE_REVENUE, MERCHANT_PAYABLE:<storeId>
  type text not null                     -- ASSET | LIABILITY | REVENUE
);
create table journal_entry (
  id uuid primary key, payment_id uuid not null, description text, created_at timestamptz not null default now()
);
create table ledger_line (
  id bigserial primary key, journal_entry_id uuid references journal_entry(id),
  account_code text references ledger_account(code),
  direction text not null check (direction in ('DEBIT','CREDIT')),
  amount_minor bigint not null check (amount_minor > 0)
);
create table reconciliation_run (
  id uuid primary key, settlement_date date not null unique, status text,
  matched int, missing_in_ledger int, missing_in_psp int, amount_mismatch int,
  report jsonb, created_at timestamptz not null default now()
);
```
Invariant (enforced in code + checked by a test and a scheduled assertion): for every journal entry,
Σ debits = Σ credits.

## Flows
**AuthorizePayment** (command consumer)
1. Idempotent on `orderId`: existing payment → re-emit current outcome.
2. Insert payment `AUTH_PENDING`, commit.
3. Call `POST mock-psp /v1/authorizations` with `Idempotency-Key = paymentId:AUTHORIZE`
   (Resilience4j: timeout 2s, retry 3x w/ backoff on 5xx/timeouts — safe because of idempotency key; circuit breaker).
4. PSP responds `202 PENDING` → wait for webhook. Hard failure (4xx decline) → `AUTH_FAILED` + outbox `PaymentAuthorizationFailed`.
   Exhausted retries / circuit open → `AUTH_UNKNOWN` (we don't know if PSP got it!).
5. **Webhook** `POST /webhooks/psp`: verify HMAC-SHA256 signature header, dedupe on `psp_event_id`,
   apply transition, outbox event.
6. **Unknown-state resolver** `@Scheduled(10s)`: for `AUTH_PENDING` older than 30s or `AUTH_UNKNOWN`,
   `GET /v1/authorizations/{idempotencyKey}` → apply result; PSP says not found → safe to fail.

**CapturePayment**: AUTHORIZED → CAPTURE_PENDING → (webhook) CAPTURED. On capture, post journal entry:
```
DEBIT  PSP_CLEARING                     total
CREDIT MERCHANT_PAYABLE:<storeId>       itemsSubtotal - commission   (commission = 10% of subtotal, config)
CREDIT PLATFORM_COMMISSION              commission
CREDIT DELIVERY_FEE_REVENUE             deliveryFee
```
**VoidPayment**: AUTHORIZED|AUTH_PENDING|AUTH_UNKNOWN → VOID_PENDING → VOIDED. Not authorized at all → ack `PaymentVoided` immediately. No ledger entry (nothing captured).

**Reconciliation** `@Scheduled(cron = "0 30 2 * * *")` + manual `POST /admin/reconciliation?date=`:
fetch `GET mock-psp /v1/settlements?date=` (list of captured psp_reference + amount), compare against
CAPTURED payments for that date: matched / missing_in_ledger / missing_in_psp / amount_mismatch. Store report.
Expose metric `quickcart.recon.discrepancies`.

## REST
- `GET /payments/{orderId}` (owner or ops), `GET /admin/ledger/balances`, `POST /admin/reconciliation?date=`
- `POST /webhooks/psp` (not routed through gateway auth; HMAC-verified)

## Tests that must exist
- Unit: journal balancing; commission rounding (use floor on paise, remainder to merchant — document it).
- IT (WireMock for PSP): decline; 5xx then success with same idempotency key; timeout → AUTH_UNKNOWN → resolver fixes it.
- IT: duplicate webhook → one transition, one event.
- IT: Void arriving before PSP webhook for authorize → ends VOIDED, no stuck AUTHORIZED.
- IT: reconciliation detects an injected mismatch.
