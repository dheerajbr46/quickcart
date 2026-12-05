-- order_db: outbox rows not published within the grace period (relay stuck or Kafka down).
select 'order' as service, 'outbox_backlog' as check_name, count(*)::text as id, 'oldest ' || min(created_at) as detail
  from outbox where published_at is null and created_at < now() - make_interval(secs => :grace)
having count(*) > 0
