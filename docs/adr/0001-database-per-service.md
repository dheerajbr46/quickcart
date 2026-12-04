# ADR-0001: Database per service
Status: Accepted

## Context
Services must evolve and scale independently; shared schemas create hidden coupling.

## Decision
Each service owns its own database (`order_db`, `inventory_db`, `payment_db`, `dispatch_db`). Locally they
share one Postgres container for laptop resources; in k8s each gets its own CloudNativePG cluster.
No service reads another service's tables. Data needed across services travels via events or sync APIs.

## Consequences
+ Independent schema changes and scaling, clear ownership.
- No cross-service joins or ACID transactions → requires saga + outbox (ADR-0002, 0003).
- Reporting across services needs an event-fed read model (out of scope).
