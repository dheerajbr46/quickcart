-- order-service schema. Saga rules: docs/04-order-saga.md.

create table orders (
    id                    uuid        primary key,
    customer_id           text        not null,
    store_id              uuid        not null,
    status                text        not null check (status in ('PENDING', 'STOCK_RESERVED', 'CONFIRMED', 'RIDER_ASSIGNED',
                                                                 'PICKED_UP', 'DELIVERED', 'CANCELLING', 'CANCELLED')),
    items                 jsonb       not null,                      -- [{sku, quantity, unitPriceMinor}], prices frozen
    items_subtotal_minor  bigint      not null check (items_subtotal_minor >= 0),
    delivery_fee_minor    bigint      not null check (delivery_fee_minor >= 0),
    total_minor           bigint      not null,
    currency              char(3)     not null,
    pickup_lat            double precision not null,                 -- store location, needed by AssignRider
    pickup_lng            double precision not null,
    dropoff_lat           double precision not null,
    dropoff_lng           double precision not null,
    payment_method_token  text        not null,                      -- PSP token, never card data
    cancel_reason         text,
    rider_id              uuid,
    idempotency_key       text        not null,
    request_hash          char(64)    not null,                      -- SHA-256 hex of the canonical request
    version               bigint      not null default 0,
    created_at            timestamptz not null default now(),
    updated_at            timestamptz not null default now(),
    check (total_minor = items_subtotal_minor + delivery_fee_minor),
    -- Scoped per customer: one customer's key can never collide with, or reveal, another's order.
    unique (customer_id, idempotency_key)
);

create index orders_customer_created on orders (customer_id, created_at desc);

create table saga_instance (
    order_id              uuid        primary key references orders (id),
    current_step          text        not null,
    step_deadline         timestamptz,
    pending_compensations text[]      not null default '{}',
    version               bigint      not null default 0,
    created_at            timestamptz not null default now(),
    updated_at            timestamptz not null default now()
);

-- The timeout scanner reads only sagas that wait for something.
create index saga_instance_deadline on saga_instance (step_deadline) where step_deadline is not null;

create table order_status_history (
    id          bigserial   primary key,
    order_id    uuid        not null references orders (id),
    from_status text,                                                -- null for the initial PENDING
    to_status   text        not null,
    reason      text,
    at          timestamptz not null,
    created_at  timestamptz not null default now()
);

create index order_status_history_order on order_status_history (order_id, id);
