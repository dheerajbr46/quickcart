-- Invariant checks over the snapshot (see invariants/snapshot-schema.sql). One row per violation:
-- (check_name, id, detail). Empty result = all invariants hold. psql variables, all in seconds:
--   grace            in-flight work is allowed this long (events between services, relay lag)
--   cancelling_max   longest a compensation round may take (CANCELLING has no saga deadline)
--   rider_assigned_max / picked_up_max   the alert-only saga steps (docs/04-order-saga.md)
with t as (select taken_at, make_interval(secs => :grace) as grace from snap_meta),
settled as (   -- orders whose last change is older than the grace period
    select o.* from snap_order o, t where o.updated_at < t.taken_at - t.grace
)
-- 1. No order in a non-terminal state past its deadline.
select 'stuck_order' as check_name, o.id::text as id,
       o.status || ' since ' || o.updated_at || coalesce(', deadline ' || o.step_deadline, ', no deadline') as detail
  from snap_order o, t
 where o.status not in ('DELIVERED', 'CANCELLED')
   and (   (o.step_deadline is not null and o.step_deadline < t.taken_at - t.grace)
        or (o.step_deadline is null and o.status in ('PENDING', 'STOCK_RESERVED', 'CONFIRMED')
                                     and o.updated_at < t.taken_at - t.grace)
        or (o.status = 'CANCELLING'     and o.updated_at < t.taken_at - t.grace - make_interval(secs => :cancelling_max))
        or (o.status = 'RIDER_ASSIGNED' and o.updated_at < t.taken_at - t.grace - make_interval(secs => :rider_assigned_max))
        or (o.status = 'PICKED_UP'      and o.updated_at < t.taken_at - t.grace - make_interval(secs => :picked_up_max)))
union all
-- 2. Every CANCELLED order is fully compensated: stock released, money not held, no rider on it.
select 'cancelled_reservation_not_released', o.id::text, 'reservation ' || r.status
  from settled o join snap_reservation r on r.order_id = o.id
 where o.status = 'CANCELLED' and r.status not in ('RELEASED', 'EXPIRED')
union all
select 'cancelled_payment_not_voided', o.id::text, 'payment ' || p.status
  from settled o join snap_payment p on p.order_id = o.id
 where o.status = 'CANCELLED' and p.status not in ('VOIDED', 'AUTH_FAILED')
union all
select 'cancelled_assignment_open', o.id::text, 'assignment ' || a.status
  from settled o join snap_assignment a on a.order_id = o.id
 where o.status = 'CANCELLED' and a.status not in ('CANCELLED', 'FAILED')
union all
-- 3. Every DELIVERED order: payment captured, stock committed, assignment delivered.
select 'delivered_payment_not_captured', o.id::text, 'payment ' || coalesce(p.status, 'missing')
  from settled o left join snap_payment p on p.order_id = o.id
 where o.status = 'DELIVERED' and p.status is distinct from 'CAPTURED'
union all
select 'delivered_reservation_not_committed', o.id::text, 'reservation ' || coalesce(r.status, 'missing')
  from settled o left join snap_reservation r on r.order_id = o.id
 where o.status = 'DELIVERED' and r.status is distinct from 'COMMITTED'
union all
select 'delivered_assignment_not_delivered', o.id::text, 'assignment ' || coalesce(a.status, 'missing')
  from settled o left join snap_assignment a on a.order_id = o.id
 where o.status = 'DELIVERED' and a.status is distinct from 'DELIVERED'
union all
-- 4. Money is only taken for orders that were picked up, and posted to the ledger exactly once.
select 'captured_without_pickup', p.order_id::text, 'order ' || coalesce(o.status, 'missing')
  from snap_payment p join snap_meta m on true left join snap_order o on o.id = p.order_id
 where p.status = 'CAPTURED' and (o.status is null or o.status not in ('PICKED_UP', 'DELIVERED'))
   and (o.updated_at is null or o.updated_at < m.taken_at - make_interval(secs => :grace))
union all
select 'journal_entries_per_capture', p.order_id::text, p.status || ' with ' || p.journal_entries || ' journal entries'
  from snap_payment p
 where (p.status = 'CAPTURED' and p.journal_entries <> 1) or (p.status <> 'CAPTURED' and p.journal_entries <> 0)
union all
-- 5. Local invariants, computed inside each service database (ledger balance, stock counters, riders, outbox).
select v.service || ':' || v.check_name, v.id, v.detail from snap_local_violation v
order by 1, 2;
