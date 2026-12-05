-- Reconciliation against the PSP's daily settlement (task 3.5, docs/services/payment-service.md).
create table reconciliation_run (
    id                uuid        primary key,
    settlement_date   date        not null unique,     -- a re-run for the same date replaces the result
    status            text        not null check (status in ('CLEAN', 'DISCREPANCIES')),
    matched           int         not null,
    missing_in_ledger int         not null,
    missing_in_psp    int         not null,
    amount_mismatch   int         not null,
    report            jsonb       not null,            -- discrepancies with references, amounts and a reason
    created_at        timestamptz not null default now(),
    updated_at        timestamptz not null default now()
);

-- "What did we capture on day D" starts from the journal, by time.
create index journal_entry_created on journal_entry (created_at);
