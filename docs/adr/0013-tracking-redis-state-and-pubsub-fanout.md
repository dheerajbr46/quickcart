# ADR-0013: Tracking keeps state in Redis, idempotent by design, and fans out over Redis pub/sub
Status: Accepted (task 3.3)

## Context
tracking-service has no database (docs/services/tracking-service.md). CLAUDE.md requires every consumer to be
idempotent "via processed_events in the same DB transaction", which cannot apply here. Second problem: Kafka gives
each instance a subset of partitions, but a customer's SSE stream can be held by any instance.

## Decisions
1. **Idempotent writes instead of a dedupe table.** Each kind of write is safe to repeat or to arrive late:
   - status: one Lua script compares the event time with the stored `statusAt` and writes only if not older
     (duplicates rewrite the same values; a DLT replay of an old status is ignored);
   - rider assignment and positions: overwrites;
   - `rider-order:{riderId}` is deleted only if it still points at the order being released (Lua compare-and-delete),
     so a replayed old `OrderDelivered` cannot unlink the rider's next order;
   - notifications, the one non-idempotent side effect: `SET notified:{order}:{status} NX` before sending →
     at most one message per (order, status) across redeliveries and instances. A crash between the mark and
     the send loses that SMS; a real provider would take the same pair as its idempotency key.
2. **Fan-out:** consumer writes Redis, then `PUBLISH track-updates:{orderId}` with a delta (status / rider /
   location, each with its own time). Every instance subscribes to `track-updates:*` and pushes to the streams it
   holds. Messages are dispatched on one thread per instance, preserving publish order.
3. **Snapshot without a gap:** a new stream is registered *before* the snapshot is read. Because Redis is written
   before publishing, an update racing the connect is in the snapshot, pushed, or both — never neither. Clients
   apply by timestamp, so "both" is harmless.
4. **Location throttle across instances:** `SET track-throttle:{order} NX PX 1000`; the position is always stored
   (snapshots are fresh), only the push is skipped.
5. **The rider→order link comes from dispatch** (`RiderAssigned`), not from the ping's `activeOrderId`: the rider
   app is a client; dispatch is the authority on who carries what.

## Alternatives
- *Every instance consumes all partitions with a unique group id:* no pub/sub, but every instance processes every
  event (N× load, N× notifications unless deduped anyway), and offsets of throwaway groups pile up. Pub/sub keeps
  the work partitioned and the fan-out cheap (only deltas).
- *Sticky routing (order id → instance) at the gateway:* breaks on rebalance/scale-out and still needs the
  consumer to reach the right instance.
- Redis pub/sub is fire-and-forget: a push lost while an instance restarts is recovered by the client's reconnect
  (new snapshot). Redis Streams would add replay, at more complexity than a live view needs.
