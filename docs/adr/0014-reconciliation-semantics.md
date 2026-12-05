# ADR-0014: Reconciliation compares by PSP reference, tolerates the midnight boundary, and only reports
Status: Accepted (task 3.5)

## Context
The PSP sends a daily settlement (captured items for a UTC day). We must prove that every capture the PSP settled
is in our ledger with the same amount, and that everything we booked was settled. Two clocks are involved: the PSP
captures first, we journal when its webhook arrives (seconds later, or minutes when webhooks are delayed).

## Decisions
1. **Unit of comparison: PSP reference.** Settled items are looked up in the whole ledger (any date), so a capture
   journaled on a different day than the PSP settled it still matches.
2. **Our side of the amount is the ledger** (the `PSP_CLEARING` debit of the capture journal), not
   `payment.amount_minor`: reconciliation checks what we *booked*, which is what finance relies on.
3. **Four outcomes:** MATCHED; AMOUNT_MISMATCH (amount or currency); MISSING_IN_LEDGER (no payment, or a payment
   with no capture journal, e.g. stuck in CAPTURE_PENDING); MISSING_IN_PSP (journaled on day D, settled neither on D
   nor on D-1). The D-1 tolerance covers "PSP captured at 23:59:59, our webhook arrived at 00:00:01". The reverse
   cannot happen: we never journal before the PSP captured.
4. **Report only.** Discrepancies are stored (`reconciliation_run.report` jsonb) and exposed as the gauge
   `quickcart.recon.discrepancies{kind}` (latest run) for alerting. Nothing is auto-corrected: the right fix differs
   per case (resolver for a stuck capture, PSP ticket for a missing settlement, reversing journal for a wrong amount),
   and the ledger is append-only anyway.
5. **Idempotent runs.** One row per settlement date, replaced on re-run (`updated_at` shows it). The nightly job runs
   at 02:30 UTC for yesterday on every instance without a lock: two concurrent runs compute the same thing and the
   upsert keeps one row. Manual re-run: `POST /admin/reconciliation?date=` (ops, service port; `/admin` is not
   exposed by the gateway). PSP down → 503 `PSP_UNAVAILABLE`, nothing stored.

## Consequences / not done
- The settlement is fetched in one call; a real PSP file would be paged or downloaded (SFTP/CSV) and stored raw for audit.
- Fees deducted by the PSP (net settlement) are out of scope: mock-psp settles gross.
- Reconciling `D` relies on the PSP's `D-1` list too (two calls per run).
