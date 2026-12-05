# ADR-0009: Saga timeout scanner locks one order at a time, orders row first
Status: Accepted (amends rule 2 in docs/04-order-saga.md)

## Context
The saga doc's scanner selects `saga_instance where step_deadline < now() for update skip locked limit 100` and
times out the whole batch in one transaction. Two problems:
- **Deadlock.** Reply handling locks the `orders` row (version-checked UPDATE) and then the `saga_instance` row.
  A scanner that locks `saga_instance` first and then updates `orders` takes the same two locks in the opposite
  order; a reply and a scan for the same order can deadlock.
- **Blast radius.** One saga whose timeout path throws (bad data, a bug) rolls back the whole batch, and the same
  batch is selected again every second: one poison saga stops all timeouts.

## Options
1. As drafted, but lock `orders` instead of `saga_instance` (fixes the deadlock, not the blast radius).
2. Read due ids without locking; then **one transaction per saga**: `select … from orders o join saga_instance s …
   where o.id = ? and s.step_deadline <= now for update of o skip locked`, re-checking the deadline under the lock.
3. A lease column on `saga_instance` (`claimed_by`, `claimed_until`). More moving parts for no gain over row locks.

## Decision
Option 2 (`SagaTimeoutScanner` + `OrderSagaOrchestrator.timeOut`). Failures are logged and counted
(`quickcart.saga.timeout_errors`) and retried on the next scan.

## Consequences
+ Same lock order as reply handling: no scanner/reply deadlock. A reply in flight is skipped; the next scan
  re-reads. A reply arriving during a timeout waits, then fails its version check and is redelivered.
+ Any number of scanners: a saga is timed out once (the lock + re-checked deadline). Verified: without the
  lock, racing scanners collide on the version check (12–52 failed attempts per run in `SagaTimeoutIT`); with it, none.
+ One bad saga costs one failed transaction per scan, not the batch.
− One round trip per saga instead of per batch: fine at the expected rate of timeouts (rare by design).
− A poison saga is retried every scan; `timeout_errors` must alert.
