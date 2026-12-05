-- inventory_db, one statement = one consistent snapshot.
-- reserved must equal the quantity held by HELD/CONFIRMED reservations; reserved can never exceed on_hand (oversell);
-- a HELD reservation past expires_at must have been expired by the expiry job.
with held as (
    select r.store_id, l.sku, sum(l.quantity) as quantity
      from reservation r join reservation_line l on l.reservation_id = r.id
     where r.status in ('HELD', 'CONFIRMED')
     group by r.store_id, l.sku
)
select 'inventory' as service, 'reserved_counter_mismatch' as check_name, sp.store_id || '/' || sp.sku as id,
       'reserved ' || sp.reserved || ', held by reservations ' || coalesce(h.quantity, 0) as detail
  from store_product sp left join held h on h.store_id = sp.store_id and h.sku = sp.sku
 where sp.reserved <> coalesce(h.quantity, 0)
union all
-- Also a check constraint on store_product; checked here too so a dropped constraint cannot hide an oversell.
select 'inventory', 'oversold', store_id || '/' || sku, 'reserved ' || reserved || ' > on_hand ' || on_hand
  from store_product where reserved > on_hand
union all
select 'inventory', 'expired_hold_not_released', order_id::text, 'HELD, expired at ' || expires_at
  from reservation where status = 'HELD' and expires_at < now() - make_interval(secs => :grace)
union all
select 'inventory', 'outbox_backlog', count(*)::text, 'oldest ' || min(created_at)
  from outbox where published_at is null and created_at < now() - make_interval(secs => :grace)
having count(*) > 0
