-- What operators did with each dead-lettered record (ADR-0011). A record with no row here is PENDING.
-- Library migration: versioned V0_x, applied out of order on databases that already have service migrations
-- (spring.flyway.out-of-order: true in each service).
create table dead_letter_action (
    dlt_topic     text        not null,
    dlt_partition int         not null,
    dlt_offset    bigint      not null,
    action        text        not null check (action in ('REPLAYED', 'DISCARDED')),
    note          text,
    acted_at      timestamptz not null default now(),
    primary key (dlt_topic, dlt_partition, dlt_offset)
);
