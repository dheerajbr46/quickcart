-- dispatch-service schema (docs/services/dispatch-service.md).

create table rider (
    id               uuid        primary key,
    name             text        not null,
    phone            text,
    home_store_id    uuid,
    status           text        not null check (status in ('OFFLINE', 'AVAILABLE', 'OFFERED', 'ASSIGNED')),
    current_order_id uuid,
    version          bigint      not null default 0,
    created_at       timestamptz not null default now(),
    updated_at       timestamptz not null default now(),
    -- a busy rider always knows which order; a free one never has one
    check ((status in ('OFFERED', 'ASSIGNED')) = (current_order_id is not null))
);

create table assignment (
    id               uuid        primary key,
    order_id         uuid        not null unique,
    store_id         uuid        not null,
    pickup_lat       double precision not null,
    pickup_lng       double precision not null,
    dropoff_lat      double precision not null,
    dropoff_lng      double precision not null,
    status           text        not null check (status in ('SEARCHING', 'OFFERED', 'ASSIGNED', 'PICKED_UP', 'DELIVERED',
                                                            'FAILED', 'CANCELLED')),
    rider_id         uuid        references rider (id),
    attempts         int         not null default 0,
    offer_expires_at timestamptz,
    search_deadline  timestamptz not null,
    created_at       timestamptz not null default now(),
    updated_at       timestamptz not null default now()
);

create index assignment_searching on assignment (created_at) where status = 'SEARCHING';
create index assignment_offer_expiry on assignment (offer_expires_at) where status = 'OFFERED';
-- One open job per rider, enforced by the database.
create unique index assignment_one_per_rider on assignment (rider_id) where status in ('OFFERED', 'ASSIGNED', 'PICKED_UP');

create table offer_log (
    id            bigserial   primary key,
    assignment_id uuid        not null references assignment (id),
    rider_id      uuid        not null references rider (id),
    outcome       text        not null,          -- OFFERED | ACCEPTED | DECLINED | TIMEOUT
    at            timestamptz not null default now()
);

create index offer_log_assignment on offer_log (assignment_id);
