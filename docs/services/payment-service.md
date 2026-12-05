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
create table reconciliation_run (           -- V2; status CLEAN | DISCREPANCIES; re-run replaces (updated_at)
  id uuid primary key, settlement_date date not null unique, status text not null,
  matched int not null, missing_in_ledger int not null, missing_in_psp int not null, amount_mismatch int not null,
  report jsonb not null, created_at timestamptz not null default now(), updated_at timestamptz not null default now()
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
   (Extended by ADR-0010 to `CAPTURE_PENDING`/`VOID_PENDING`; "not found" means the code `AUTHORIZATION_NOT_FOUND`.)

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

## Implementation decisions (task 1.7)
- **Never call the PSP inside a transaction.** Each command: one transaction (dedupe row + state change, e.g.
  insert `AUTH_PENDING`) commits, then the PSP is called, then the result is applied in a new transaction. A crash
  in between leaves a `*_PENDING` row for the Phase 2 resolver.
- `pspReference` is stored from the 202 response (or the first webhook, whichever is first), so a void can be sent
  before the authorization outcome is known.
- Every status change is a compare-and-set (`UPDATE … WHERE status = ANY(:from) RETURNING`). Races like "void vs.
  authorization webhook" are settled by Postgres; the loser's update matches no row and it does nothing.
- Webhook: HMAC verified over the raw bytes **before** parsing, compared in constant time; dedupe on
  `psp_event_id` in the same transaction as the transition; a webhook for an unknown payment answers 404 so the
  PSP redelivers it (the dedupe row rolls back with it).
- Late/odd webhooks: `AUTHORIZATION_SUCCEEDED` after we voided → ignored (the void won); `AUTHORIZATION_DECLINED`
  while `VOID_PENDING` → `VOIDED` + `PaymentVoided` (nothing is held).
- `VoidPayment` with no payment row → ack `PaymentVoided(paymentId=null)`: `AuthorizePayment` for that order would
  be earlier on the same partition, so it cannot arrive later. After `AUTH_FAILED` → ack at once.
- Ledger: commission in **basis points** (int, default 1000) and floored to the paisa; remainder to the merchant;
  zero-amount lines omitted. The DB enforces the invariant too: a **deferred constraint trigger** rejects an
  unbalanced journal at COMMIT, and `ledger_line`/`journal_entry` are append-only (triggers). A scheduled job
  exports `quickcart.ledger.unbalanced_entries` (always 0).
- `payment_attempt.idempotency_key` is indexed, not unique: retries of one operation reuse the key, and the table
  must record every call. `payment.correlation_id` added so webhook-driven events keep the saga's correlation id.
- The PSP client pins HTTP/1.1: the JDK client's h2c upgrade attempt was reset by Jetty (WireMock).
- Verified against the real mock-psp over Kafka: authorize → AUTHORIZED, `tok_decline` → AUTH_FAILED,
  capture → CAPTURED with the 4-line journal (12499 = 9000 + 999 + 2500).

## Implementation decisions (tasks 2.3–2.4, ADR-0010)
- `PspResilience`: Retry(3 attempts, 200 ms exponential ×2) wraps CircuitBreaker(count window 20, min 10 calls,
  50 %, 10 s open), around **one HTTP attempt**. Only `Unavailable` (5xx/timeout/I/O) is retried, carried through
  Resilience4j as `PspUnavailableException`; 4xx is returned at once. Open breaker → `Unavailable(CIRCUIT_OPEN)`
  → `AUTH_UNKNOWN`, no network call. Each attempt is a `payment_attempt` row and a `quickcart.payment.psp_calls` timer.
- `PaymentResolver` (config `quickcart.payment.resolver.*`: enabled, interval 10s, stale-after 30s, batch-size 50)
  — decision table in ADR-0010. Lookups are a single attempt. Metrics `quickcart.payment.resolver{status,outcome}`,
  `quickcart.payment.resolver_errors`, `quickcart.payment.resolver_inconsistent` (PSP has no authorization for a
  payment we think is authorized/captured).
- `PaymentOutcomes` holds the compare-and-set transitions + events (+ journal on capture); `WebhookService` and the
  resolver both use it, so the two paths cannot drift apart.
- "PSP has no such authorization" = 404 **with** code `AUTHORIZATION_NOT_FOUND` (mock-psp changed from `NOT_FOUND`);
  any other 404 is treated as unavailable, for lookups and for voids.
- The client expands the key as a URI variable, so `:` goes out as `%3A`; mock-psp decodes it (tested in `MockPspIT`).
- `PaymentResilienceIT` (12 tests, WireMock): 5xx-then-202 with the same key (2 attempts recorded); 4xx not retried;
  timeout ×3 → `AUTH_UNKNOWN` → resolver → `AUTHORIZED` and the PSP's later webhook emits nothing; not-found →
  `AUTH_FAILED(PSP_UNAVAILABLE)`; DECLINED; generic 404 / 500 lookup changes nothing; PENDING waits; breaker opens
  after 4 failing commands and the next authorization is not attempted; void while `AUTH_UNKNOWN` → resolver finds
  the reference → void sent → late authorization webhook ignored → `VOIDED`; lost void webhook; void 404 with and
  without the code; failed capture re-sent with the same key, then lost capture webhook → `CAPTURED` with one
  balanced journal. Mutation-checked: removing retry, retrying 4xx, treating any 404 as not-found (lookup and void),
  and not re-sending a pending void each fail their test.

## REST
- `GET /payments/{orderId}` (owner or ops), `GET /admin/ledger/balances`, `POST /admin/reconciliation?date=`
- `POST /webhooks/psp` (not routed through gateway auth; HMAC-verified)

## Tests that must exist
- Unit: journal balancing; commission rounding (use floor on paise, remainder to merchant — document it).
- IT (WireMock for PSP): decline; 5xx then success with same idempotency key; timeout → AUTH_UNKNOWN → resolver fixes it.
- IT: duplicate webhook → one transition, one event.
- IT: Void arriving before PSP webhook for authorize → ends VOIDED, no stuck AUTHORIZED.
- IT: reconciliation detects an injected mismatch.

## Implementation decisions (task 3.5, ADR-0014)
- Pure comparison in `domain/recon/Reconciliation` (unit-tested); `ReconciliationService` fetches the PSP settlement
  for D and D-1, reads our captures (by reference, any date; and journaled on D), compares, upserts the run, updates
  the gauge `quickcart.recon.discrepancies{kind}`.
- Ledger amount = the capture journal's `PSP_CLEARING` debit. A capture journaled on D but settled by the PSP on D-1
  is not a discrepancy (midnight boundary). Reconciliation never changes payments or the ledger.
- Nightly `@Scheduled(cron = quickcart.payment.reconciliation.cron, zone = UTC)`, default `0 30 2 * * *`, reconciles
  yesterday; failures are logged with the manual re-run command.
- API (ops, `/admin/**`, service port only): `POST /admin/reconciliation?date=YYYY-MM-DD` → summary + discrepancies
  (future date 400; PSP unavailable 503 `PSP_UNAVAILABLE`, nothing stored); `GET /admin/reconciliation/{date}` →
  stored run or 404 `RECONCILIATION_NOT_FOUND`.
- Tests: `ReconciliationTest` (7) for each rule; `ReconciliationIT` (4): one day with every kind (matched, amount
  mismatch, unknown reference, stuck CAPTURE_PENDING, journaled-not-settled, late webhook across midnight) → API,
  stored row and gauges; re-run replaces the row and clears the gauge; PSP 500 → 503 and nothing stored; auth/400/404.
  Mutation-checked: midnight tolerance, amount comparison, not-journaled check, upsert, gauge update.
- Live check: mock-psp keeps authorizations in memory, so restarting it makes earlier captures MISSING_IN_PSP —
  reconciliation reports exactly that; a fresh order reconciles MATCHED.
