# ADR-0005: JSON events with a versioned envelope
Status: Accepted

## Context
Services need a shared, evolvable contract for Kafka messages.

## Decision
JSON payloads inside an `EventEnvelope` with `eventType` + `version`; records shared via `libs/event-contracts`;
only additive changes; consumers ignore unknown fields.

## Alternatives
Avro/Protobuf + Schema Registry: enforced compatibility and smaller payloads, but extra infrastructure and
tooling for a portfolio project. Documented as an upgrade path.

## Consequences
+ Readable in Kafka UI, simple tooling.
- Compatibility is enforced by discipline and tests, not by a registry.
- Shared library couples deploys slightly (mitigated by additive-only changes).
