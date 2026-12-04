# ADR-0006: Authorize at confirmation, capture at pickup
Status: Accepted

## Context
Orders can fail after payment (no rider, stock issue). Refunding a captured charge is slower and costlier for
the customer than releasing an authorization hold.

## Decision
Authorize when stock is reserved; capture when the rider picks up the order. Compensation before pickup = void.

## Consequences
+ Cancellations before pickup never move money; ledger entries exist only for captured payments.
+ Mirrors how card payments work for deliveries.
- Authorizations can expire if pickup is very late (not an issue at 10–30 min).
- Capture can fail after pickup → must be retried and alerted (payment stays CAPTURE_PENDING; resolver job retries).
