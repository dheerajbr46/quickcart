-- Shipped by libs/messaging-support. Each service adds classpath:db/messaging to spring.flyway.locations.

create table outbox (
    id           uuid        primary key,                  -- = envelope eventId
    -- Publish order. created_at cannot be used: now() is the same for every row of one transaction.
    seq          bigint      generated always as identity,
    topic        text        not null,
    message_key  text        not null,
    -- floorMod(message_key.hashCode(), buckets). One relay owns a bucket at a time, so per-key order holds (ADR-0007).
    bucket       smallint    not null check (bucket >= 0),
    event_type   text        not null,
    payload      jsonb       not null,                     -- full envelope
    headers      jsonb,                                    -- W3C trace context captured at write time
    created_at   timestamptz not null default now(),
    published_at timestamptz
);

create index outbox_unpublished on outbox (bucket, seq) where published_at is null;
create index outbox_published_at on outbox (published_at) where published_at is not null;

create table processed_events (
    event_id     uuid        primary key,
    processed_at timestamptz not null default now()
);

create index processed_events_processed_at on processed_events (processed_at);
