-- payment_db: every journal entry balances (the DB also enforces it at commit); no payment left unresolved.
select 'payment' as service, 'unbalanced_journal' as check_name, journal_entry_id::text as id,
       'debits ' || debits || ', credits ' || credits as detail
  from (select journal_entry_id,
               sum(amount_minor) filter (where direction = 'DEBIT') as debits,
               sum(amount_minor) filter (where direction = 'CREDIT') as credits
          from ledger_line group by journal_entry_id) j
 where debits is distinct from credits
union all
select 'payment', 'journal_entry_without_lines', j.id::text, 'payment ' || j.payment_id
  from journal_entry j where not exists (select 1 from ledger_line l where l.journal_entry_id = j.id)
union all
-- The resolver handles these after 30s; still pending long after means it is not working.
select 'payment', 'payment_unresolved', order_id::text, status || ' since ' || updated_at
  from payment where status in ('AUTH_PENDING', 'AUTH_UNKNOWN', 'CAPTURE_PENDING', 'VOID_PENDING')
                 and updated_at < now() - make_interval(secs => :grace) - interval '30 seconds'
union all
select 'payment', 'outbox_backlog', count(*)::text, 'oldest ' || min(created_at)
  from outbox where published_at is null and created_at < now() - make_interval(secs => :grace)
having count(*) > 0
