# ADR-0002: Orchestrated saga for order placement
Status: Accepted

## Context
Placing an order touches inventory, payment and dispatch, each with its own DB. We need all-or-compensate behavior.

## Options
1. **Choreography** — each service reacts to others' events. Low coupling to a central component, but the
   flow is implicit, spread across services, and hard to reason about with timeouts and compensations.
2. **Orchestration** — order-service sends commands and tracks state explicitly.
3. Two-phase commit — not supported across Kafka + independent DBs; blocks on coordinator failure.

## Decision
Orchestration in order-service with a persisted saga state, step deadlines, and explicit compensation tracking.

## Consequences
+ Whole flow visible in one state machine; unit-testable; easy to add timeouts and metrics.
+ Late/duplicate replies handled in one place.
- order-service is coupled to participants' command contracts.
- Orchestrator must be highly available → stateless instances + DB state + SKIP LOCKED scanner.
