# 03 — Events & Commands (the contract)

All records live in `libs/event-contracts` under `com.quickcart.contracts`.
Changing a payload = bump `version` and stay backward compatible (add fields only; consumers ignore unknown fields).
Added fields must be nullable reference types: Jackson 3 rejects a message that lacks a primitive field.

## Envelope
Every Kafka message value is an `EventEnvelope`:
```java
public record EventEnvelope(
    UUID eventId,          // unique per message; idempotency key for consumers
    String eventType,      // e.g. "ReserveStock", "StockReserved"
    int version,           // payload schema version, starts at 1
    Instant occurredAt,
    String aggregateId,    // orderId (or riderId for locations)
    UUID correlationId,    // = orderId for the whole saga; ties logs together
    UUID causationId,      // eventId of the message that caused this one (nullable)
    JsonNode payload
) {}
```
Kafka headers: `eventType`, plus W3C `traceparent` (added automatically by OTel agent).
Message key: `aggregateId`.

## Topics
| Topic | Key | Partitions | Producer | Consumers |
|---|---|---|---|---|
| `inventory.commands` | orderId | 6 | order | inventory |
| `inventory.events` | orderId | 6 | inventory | order |
| `payment.commands` | orderId | 6 | order | payment |
| `payment.events` | orderId | 6 | payment | order |
| `dispatch.commands` | orderId | 6 | order | dispatch |
| `dispatch.events` | orderId | 6 | dispatch | order, tracking |
| `order.events` | orderId | 6 | order | tracking |
| `rider.locations` | riderId | 6 | rider-simulator | dispatch, tracking |
| `*.DLT` | same | 1 | error handlers | the owning service: `/admin/dlt` (ADR-0011) |

Retention: 7 days (locations: 1 hour, `cleanup.policy=delete`). Replication factor 1 locally, 3 in "prod" docs.

## Commands (order-service → participants)
```java
// inventory.commands
record ReserveStock(UUID orderId, UUID storeId, List<LineItem> items, int holdSeconds) {}
record ConfirmReservation(UUID orderId) {}                // removes expiry; hold until pickup
record ReleaseStock(UUID orderId, String reason) {}       // compensation; no-op if nothing held
record CommitStock(UUID orderId) {}                       // at pickup: on_hand -= qty, reserved -= qty
record LineItem(String sku, int quantity) {}

// payment.commands
record AuthorizePayment(UUID orderId, String customerId, long amountMinor, String currency,
                        String paymentMethodToken, UUID storeId, long itemsSubtotalMinor, long deliveryFeeMinor) {}
record CapturePayment(UUID orderId) {}
record VoidPayment(UUID orderId, String reason)  {}       // compensation; no-op if not authorized

// dispatch.commands
record AssignRider(UUID orderId, UUID storeId, GeoPoint pickup, GeoPoint dropoff) {}
record CancelAssignment(UUID orderId, String reason) {}
record GeoPoint(double lat, double lng) {}
```

## Replies / domain events
```java
// inventory.events
record StockReserved(UUID orderId, UUID reservationId, Instant expiresAt) {}
record StockReservationFailed(UUID orderId, String reason, List<String> unavailableSkus) {}
record ReservationConfirmed(UUID orderId) {}
record StockReleased(UUID orderId, String reason) {}
record StockCommitted(UUID orderId) {}
record ReservationExpired(UUID orderId) {}                // emitted by expiry job

// payment.events
record PaymentAuthorized(UUID orderId, UUID paymentId, long amountMinor, String currency) {}
record PaymentAuthorizationFailed(UUID orderId, String reason) {}   // DECLINED, PSP_UNAVAILABLE, ...
record PaymentCaptured(UUID orderId, UUID paymentId, long amountMinor, String currency) {}
record PaymentVoided(UUID orderId, UUID paymentId) {}

// dispatch.events
record RiderAssigned(UUID orderId, UUID riderId, int etaSeconds) {}
record RiderAssignmentFailed(UUID orderId, String reason) {}        // NO_RIDERS_AVAILABLE
record AssignmentCancelled(UUID orderId, UUID riderId) {}           // ack for CancelAssignment (riderId nullable)
record OrderPickedUp(UUID orderId, UUID riderId, Instant at) {}
record OrderDelivered(UUID orderId, UUID riderId, Instant at) {}

// order.events  (public status feed)
record OrderStatusChanged(UUID orderId, String customerId, String fromStatus, String toStatus,
                          String reason, Instant at) {}

// rider.locations
record RiderLocationUpdated(UUID riderId, double lat, double lng, Instant at, UUID activeOrderId) {}
```

## Rules
- Commands are named imperatively; events in past tense.
- Participants reply to every command, including no-ops (e.g. `ReleaseStock` when nothing held →
  still emit `StockReleased`) so the orchestrator can advance.
- Consumers must tolerate duplicates AND out-of-order replies (see saga doc: late replies).
- `EventTypes` registry class maps `eventType` string → record class for deserialization.
