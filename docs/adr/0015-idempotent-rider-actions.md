# ADR-0015: Rider actions are idempotent: a repeat of a successful action succeeds again
Status: Accepted (task 4.4)

## Context
The rider app (and our simulator) retries a call when the answer is lost: gateway error, timeout, phone changing
networks. Accept, pickup and deliver were strict state transitions, so the retry of a call that had in fact
succeeded got `409 OFFER_NOT_AVAILABLE` / `INVALID_STATE`. The client concluded it had lost the order and dropped
it: the order stayed RIDER_ASSIGNED or PICKED_UP forever and the rider stayed "busy" in dispatch (B36: 6 orders
during the first flash-sale run).

## Decision
For the rider who owns the assignment, a repeat of an action that already took effect answers success again with
the same body and emits no event: accept when ASSIGNED → 200, pickup when PICKED_UP → 204, deliver when DELIVERED
→ 204. Out-of-order or stale calls (accept after pickup, pickup after delivery) stay 409. Ownership is checked first
(another rider still gets 403).

## Why not idempotency keys (as on POST /orders)?
The state itself is the key: each action has exactly one meaning per (rider, order), so "already in the target
state" identifies the repeat. No extra table, and it also covers a client that did not send a key.

## Consequences
- Retrying is safe for any client; the simulator's "retry next tick" design is now correct.
- One event per transition still holds (the replay path returns before publishing); tested by
  `DispatchIT.retriedRiderActions_succeedAgain_andEmitOneEventEach`.
