-- dispatch_db: a busy rider has exactly the open assignment that names them, and the jobs keep up.
with open_assignment as (
    select order_id, rider_id, status from assignment where status in ('OFFERED', 'ASSIGNED', 'PICKED_UP')
)
select 'dispatch' as service, 'rider_busy_without_assignment' as check_name, r.id::text as id,
       r.status || ' for order ' || coalesce(r.current_order_id::text, 'none') as detail
  from rider r
 where r.status in ('OFFERED', 'ASSIGNED')
   and not exists (select 1 from open_assignment a where a.rider_id = r.id and a.order_id = r.current_order_id)
union all
select 'dispatch', 'assignment_rider_mismatch', a.order_id::text, 'assignment ' || a.status || ', rider ' || coalesce(r.status, 'missing')
  from open_assignment a left join rider r on r.id = a.rider_id
 where r.status is distinct from (case a.status when 'OFFERED' then 'OFFERED' else 'ASSIGNED' end)
    or r.current_order_id is distinct from a.order_id
union all
select 'dispatch', 'offer_not_expired', order_id::text, 'offer expired at ' || offer_expires_at
  from assignment where status = 'OFFERED' and offer_expires_at < now() - make_interval(secs => :grace)
union all
select 'dispatch', 'search_past_deadline', order_id::text, 'deadline ' || search_deadline
  from assignment where status = 'SEARCHING' and search_deadline < now() - make_interval(secs => :grace)
union all
select 'dispatch', 'outbox_backlog', count(*)::text, 'oldest ' || min(created_at)
  from outbox where published_at is null and created_at < now() - make_interval(secs => :grace)
having count(*) > 0
