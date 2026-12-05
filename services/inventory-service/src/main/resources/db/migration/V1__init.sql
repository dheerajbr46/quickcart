create table store (
    id               uuid primary key,
    name             text             not null,
    lat              double precision not null,
    lng              double precision not null,
    service_radius_m int              not null default 3000 check (service_radius_m > 0),
    active           boolean          not null default true,
    created_at       timestamptz      not null default now()
);

create table product (
    sku        text primary key,
    name       text        not null,
    category   text        not null,
    image_url  text,
    created_at timestamptz not null default now()
);

create table store_product (
    store_id    uuid        not null references store (id),
    sku         text        not null references product (sku),
    price_minor bigint      not null check (price_minor >= 0),
    currency    text        not null default 'INR',
    on_hand     int         not null check (on_hand >= 0),
    reserved    int         not null default 0 check (reserved >= 0),
    created_at  timestamptz not null default now(),
    updated_at  timestamptz not null default now(),
    primary key (store_id, sku),
    check (reserved <= on_hand)       -- safety net behind the conditional UPDATE (ADR-0004)
);

create table reservation (
    id         uuid primary key,
    order_id   uuid        not null unique,
    store_id   uuid        not null references store (id),
    status     text        not null check (status in ('HELD', 'CONFIRMED', 'RELEASED', 'COMMITTED', 'EXPIRED')),
    expires_at timestamptz,           -- null once CONFIRMED
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);

create table reservation_line (
    reservation_id uuid not null references reservation (id),
    sku            text not null,
    quantity       int  not null check (quantity > 0),
    created_at     timestamptz not null default now(),
    primary key (reservation_id, sku)
);

create index reservation_held_expiry on reservation (expires_at) where status = 'HELD';
