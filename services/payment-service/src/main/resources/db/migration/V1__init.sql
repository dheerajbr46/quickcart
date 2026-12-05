-- payment-service schema (docs/services/payment-service.md).

create table payment (
    id                   uuid        primary key,
    order_id             uuid        not null unique,
    customer_id          text        not null,
    store_id             uuid        not null,
    amount_minor         bigint      not null check (amount_minor > 0),
    items_subtotal_minor bigint      not null check (items_subtotal_minor >= 0),
    delivery_fee_minor   bigint      not null check (delivery_fee_minor >= 0),
    currency             char(3)     not null,
    status               text        not null check (status in ('AUTH_PENDING', 'AUTH_UNKNOWN', 'AUTHORIZED', 'AUTH_FAILED',
                                                                'CAPTURE_PENDING', 'CAPTURED', 'VOID_PENDING', 'VOIDED')),
    psp_reference        text        unique,
    failure_reason       text,
    correlation_id       uuid,                       -- the saga's correlation id, for events sent from webhooks
    version              bigint      not null default 0,
    created_at           timestamptz not null default now(),
    updated_at           timestamptz not null default now(),
    check (amount_minor = items_subtotal_minor + delivery_fee_minor)
);

-- The resolver (Phase 2) scans unresolved payments.
create index payment_unresolved on payment (updated_at)
    where status in ('AUTH_PENDING', 'AUTH_UNKNOWN', 'CAPTURE_PENDING', 'VOID_PENDING');

-- Every PSP call, for audit and debugging. The idempotency key repeats across retries of one
-- operation, so it is indexed, not unique (the spec's "unique" would allow only one row per operation).
create table payment_attempt (
    id              uuid        primary key,
    payment_id      uuid        not null references payment (id),
    operation       text        not null check (operation in ('AUTHORIZE', 'CAPTURE', 'VOID')),
    idempotency_key text        not null,
    http_status     int,
    outcome         text        not null,
    latency_ms      int         not null,
    created_at      timestamptz not null default now()
);

create index payment_attempt_payment on payment_attempt (payment_id, created_at);
create index payment_attempt_key on payment_attempt (idempotency_key);

create table psp_webhook_event (
    psp_event_id text        primary key,
    payload      jsonb       not null,
    received_at  timestamptz not null default now()
);

create table ledger_account (
    code       text        primary key,
    type       text        not null check (type in ('ASSET', 'LIABILITY', 'REVENUE')),
    created_at timestamptz not null default now()
);

insert into ledger_account (code, type) values
    ('PSP_CLEARING', 'ASSET'),
    ('PLATFORM_COMMISSION', 'REVENUE'),
    ('DELIVERY_FEE_REVENUE', 'REVENUE');

create table journal_entry (
    id          uuid        primary key,
    payment_id  uuid        not null references payment (id),
    description text,
    created_at  timestamptz not null default now()
);

create index journal_entry_payment on journal_entry (payment_id);

create table ledger_line (
    id               bigserial   primary key,
    journal_entry_id uuid        not null references journal_entry (id),
    account_code     text        not null references ledger_account (code),
    direction        text        not null check (direction in ('DEBIT', 'CREDIT')),
    amount_minor     bigint      not null check (amount_minor > 0),
    created_at       timestamptz not null default now()
);

create index ledger_line_entry on ledger_line (journal_entry_id);
create index ledger_line_account on ledger_line (account_code);

-- Double-entry invariant enforced by the database: checked at COMMIT (deferred), once all lines of an
-- entry are in, so no code path can commit an unbalanced journal.
create function ledger_check_balanced() returns trigger language plpgsql as $$
declare
    debits  bigint;
    credits bigint;
begin
    select coalesce(sum(amount_minor) filter (where direction = 'DEBIT'), 0),
           coalesce(sum(amount_minor) filter (where direction = 'CREDIT'), 0)
      into debits, credits
      from ledger_line
     where journal_entry_id = new.journal_entry_id;
    if debits <> credits then
        raise exception 'journal entry % is unbalanced: debits %, credits %', new.journal_entry_id, debits, credits
            using errcode = 'check_violation';
    end if;
    return null;
end
$$;

create constraint trigger ledger_line_balanced
    after insert on ledger_line
    deferrable initially deferred
    for each row execute function ledger_check_balanced();

-- The ledger is append-only: corrections are new, reversing entries.
create function ledger_append_only() returns trigger language plpgsql as $$
begin
    raise exception 'ledger is append-only (% on %)', tg_op, tg_table_name using errcode = 'restrict_violation';
end
$$;

create trigger ledger_line_append_only before update or delete on ledger_line
    for each row execute function ledger_append_only();
create trigger journal_entry_append_only before update or delete on journal_entry
    for each row execute function ledger_append_only();
