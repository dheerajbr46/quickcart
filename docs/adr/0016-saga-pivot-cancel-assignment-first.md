# ADR-0016: Cancel the rider assignment first; a pickup that wins the race moves the order forward
Status: Accepted (task 4.4)

## Context
In CONFIRMED the saga waits for a rider (10 min). On timeout it used to send CancelAssignment, VoidPayment and
ReleaseStock together, and dispatch acknowledged every CancelAssignment, even for an assignment already DELIVERED.
During a load test Kafka was down for minutes; riders kept working over HTTP and their OrderPickedUp/OrderDelivered
events waited in dispatch's outbox. The saga's rider timeout fired, it voided the payment and released the stock,
and dispatch acknowledged: two orders were delivered and never paid for (B39, caught by `check-invariants`).
Nothing about this needs an outage: any consumer lag longer than the remaining deadline does it.

## Decision
1. **Pivot.** Once the rider has picked up, the order can only go forward. The saga's knowledge of that is late
   by design (asynchronous), so the participant that knows decides: dispatch.
2. **Sequential compensation.** When a cancellation includes the assignment (rider timeout, no rider, reservation
   expired), the saga sends CancelAssignment alone. VoidPayment / ReleaseStock follow when AssignmentCancelled
   arrives (pending compensations are persisted, so this survives restarts).
3. **Dispatch refuses a cancel after pickup** and re-announces the facts (OrderPickedUp, + OrderDelivered if
   delivered) instead of AssignmentCancelled.
4. **Saga:** OrderPickedUp in CANCELLING while the assignment cancel is pending → PICKED_UP with CommitStock +
   CapturePayment; the cancellation is abandoned (cancel reason cleared, history reason `PICKED_UP_BEFORE_CANCEL`).

## Alternatives
- Longer rider timeout: makes the window rarer, not closed.
- Ask dispatch synchronously before cancelling: a sync dependency inside the saga, and still racy.
- Let dispatch own the whole decision (choreography): bigger change; the orchestrator keeps the flow readable.

## Consequences
- Cancellation with an assignment takes one more round trip (the customer sees CANCELLING a bit longer).
- No new event types; existing messages, new rules. Old in-flight sagas are safe: repeated VoidPayment /
  ReleaseStock are idempotent.
- Residual: if the stock hold had already expired (RESERVATION_EXPIRED) and the rider picks up anyway, inventory
  logs `commit_without_reservation` (an error metric) — goods left without a hold; an ops alert, not a silent loss.
- Tests: `OrderTest` (race and normal path), `SagaTimeoutIT.riderTimeout_racingAPickup_goesForward_capturesNotVoids`,
  `DispatchIT.cancelAfterPickupOrDelivery_isRefused_andReannouncesWhatHappened`; 3 mutants killed.
