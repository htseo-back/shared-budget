-- schema-check.sql의 임시 DB 트랜잭션 안에서만 실행합니다.
-- 서버 시간대와 무관하게 서울 날짜로 검사해야 합니다.
set local time zone 'UTC';
do $$
declare
  v_function text;
  v_role text;
begin
  foreach v_function in array array['public.withdraw_card_payment(text,text)',
    'public.card_report_status(text,jsonb)', 'public.card_work_days(text,date)',
    'public.collector_put_work_days(text,jsonb)'] loop
    assert has_function_privilege('anon', v_function, 'EXECUTE'), 'anon sharing RPC grant missing';
    assert has_function_privilege('authenticated', v_function, 'EXECUTE'), 'member sharing RPC grant missing';
    assert not has_function_privilege('service_role', v_function, 'EXECUTE'), 'service role sharing RPC grant remains';
    assert (select prosecdef and proconfig = array['search_path=public']
      from pg_proc where oid = v_function::regprocedure), 'sharing RPC definer/search path incorrect';
    assert not exists (select 1 from pg_proc p, lateral aclexplode(p.proacl) a
      where p.oid = v_function::regprocedure and a.grantee = 0 and a.privilege_type = 'EXECUTE'),
      'PUBLIC can execute sharing RPC';
  end loop;
  assert (select bool_and(relrowsecurity) from pg_class
    where oid in ('public.transfers'::regclass, 'public.work_days'::regclass)), 'sharing RLS missing';
  assert not exists (select 1 from pg_policy where polrelid = 'public.work_days'::regclass), 'work-day policies exist';
  assert (select array_agg(polcmd::text order by polcmd) from pg_policy
    where polrelid = 'public.transfers'::regclass) = array['a', 'd', 'r'], 'transfer policies incorrect';
  foreach v_role in array array['anon', 'authenticated'] loop
    assert not has_table_privilege(v_role, 'public.work_days', 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER'),
      'web role has work-day table privilege';
    assert not has_any_column_privilege(v_role, 'public.work_days', 'SELECT,INSERT,UPDATE,REFERENCES'),
      'web role has work-day column privilege';
  end loop;
  assert not has_table_privilege('anon', 'public.transfers', 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER'),
    'anon transfer privileges remain';
  assert not has_any_column_privilege('anon', 'public.transfers', 'SELECT,INSERT,UPDATE,REFERENCES'),
    'anon transfer column privileges remain';
  assert not has_any_column_privilege('authenticated', 'public.transfers', 'UPDATE'), 'member can update transfers';
  assert (select count(*) from pg_publication_tables where pubname = 'supabase_realtime'
    and schemaname = 'public' and tablename = 'transfers') = 1, 'transfer realtime missing or duplicated';
  assert not exists (select 1 from pg_publication_tables where pubname = 'supabase_realtime'
    and schemaname = 'public' and tablename = 'work_days'), 'work days published to web';
  assert (select amount = 250000 and sent_on = '2026-01-10' and memo = '재실행 보존 시험'
    and created_by = '00000000-0000-0000-0000-000000000002' and created_at = '2026-01-10T19:00:00+09:00'
    from public.transfers where id = '50000000-0000-0000-0000-000000000001'), 'transfer lost on reapply';
  assert (select kind = 'none' and leaves = '[{"all_day":true}]' and start_at is null and end_at is null
    and read_at = '2000-01-02T09:00:00+09:00' and device_id = '10000000-0000-0000-0000-000000000001'
    from public.work_days where work_date = '2000-01-01'), 'work day lost on reapply';
  begin
    insert into public.work_days (work_date, kind) values ('2000-01-02', 'unknown');
    raise exception 'work-day kind constraint missing';
  exception when check_violation then null;
  end;
  begin
    insert into public.work_days (work_date, kind, leaves) values ('2000-01-02', 'none', '{}');
    raise exception 'work-day array constraint missing';
  exception when check_violation then null;
  end;
end;
$$;

set role authenticated;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000001';
do $$
declare
  v_amount integer;
  v_from uuid;
  v_to uuid;
begin
  insert into public.transfers (sent_on, amount, from_member, to_member)
    values ('2026-12-15', 1, '00000000-0000-0000-0000-000000000002', auth.uid());
  insert into public.transfers (sent_on, amount, from_member, to_member, memo)
    values ('2026-12-15', 2147483647, auth.uid(), '00000000-0000-0000-0000-000000000002', repeat('😀', 100));
  assert (select created_by = auth.uid() and created_at = now() and memo = ''
    from public.transfers where amount = 1), 'transfer defaults or member insert failed';
  foreach v_amount in array array[0, -1] loop
    begin
      insert into public.transfers (sent_on, amount, from_member, to_member)
        values (current_date, v_amount, auth.uid(), '00000000-0000-0000-0000-000000000002');
      raise exception 'non-positive transfer accepted';
    exception when check_violation then null;
    end;
  end loop;
  begin
    insert into public.transfers (sent_on, amount, from_member, to_member)
      values (current_date, 1, auth.uid(), auth.uid());
    raise exception 'self transfer accepted';
  exception when check_violation then null;
  end;
  for v_from, v_to in select * from (values
    ('00000000-0000-0000-0000-000000000001'::uuid, '00000000-0000-0000-0000-000000000003'::uuid),
    ('00000000-0000-0000-0000-000000000003'::uuid, '00000000-0000-0000-0000-000000000001'::uuid)
  ) ids(sender, recipient) loop
    begin
      insert into public.transfers (sent_on, amount, from_member, to_member) values (current_date, 1, v_from, v_to);
      raise exception 'non-member transfer endpoint accepted';
    exception when foreign_key_violation then null;
    end;
  end loop;
  begin
    insert into public.transfers (sent_on, amount, from_member, to_member, memo)
      values (current_date, 1, auth.uid(), '00000000-0000-0000-0000-000000000002', repeat('가', 101));
    raise exception 'oversized transfer memo accepted';
  exception when check_violation then null;
  end;
  begin
    insert into public.transfers (sent_on, amount, from_member, to_member, created_by)
      values (current_date, 1, auth.uid(), '00000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-000000000002');
    raise exception 'transfer author forgery accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.transfers set memo = '수정';
    raise exception 'transfer update accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    perform work_date from public.work_days;
    raise exception 'member read work days';
  exception when insufficient_privilege then null;
  end;
  begin
    insert into public.work_days (work_date, kind) values (current_date, 'none');
    raise exception 'member inserted work day';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.work_days set leaves = '[]';
    raise exception 'member updated work day';
  exception when insufficient_privilege then null;
  end;
  begin
    delete from public.work_days;
    raise exception 'member deleted work day';
  exception when insufficient_privilege then null;
  end;
end;
$$;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000003';
do $$
declare
  v_count integer;
begin
  assert (select count(*) from public.transfers) = 0, 'outsider read transfers';
  delete from public.transfers;
  get diagnostics v_count = row_count;
  assert v_count = 0, 'outsider deleted transfer';
  begin
    insert into public.transfers (sent_on, amount, from_member, to_member)
      values (current_date, 1, '00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000002');
    raise exception 'outsider inserted transfer';
  exception when insufficient_privilege then null;
  end;
end;
$$;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000002';
do $$
declare
  v_count integer;
begin
  assert (select count(*) from public.transfers) = 3, 'partner cannot read shared transfers';
  delete from public.transfers where amount in (1, 2147483647);
  get diagnostics v_count = row_count;
  assert v_count = 2, 'partner cannot delete shared transfers';
end;
$$;
reset role;
set role anon;
set request.jwt.claim.sub = '';
do $$
begin
  begin
    perform id from public.transfers;
    raise exception 'anon read transfers';
  exception when insufficient_privilege then null;
  end;
  begin
    perform leaves from public.work_days;
    raise exception 'anon read work days';
  exception when insufficient_privilege then null;
  end;
end;
$$;
reset role;

-- 독립된 기기로 종류·해제·기기별 철회 범위를 검사합니다.
set role authenticated;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000001';
select public.create_device('분류 시험 카드 1', 'card') as sharing_card_one \gset
select public.create_device('근무 시험 수집기 1', 'collector') as work_collector_one \gset
select set_config('budget.sharing_card_one', :'sharing_card_one', false) as ignored \gset
select set_config('budget.work_collector_one', :'work_collector_one', false) as ignored \gset
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000002';
select public.create_device('분류 시험 카드 2', 'card') as sharing_card_two \gset
select public.create_device('근무 시험 수집기 2', 'collector') as work_collector_two \gset
select set_config('budget.sharing_card_two', :'sharing_card_two', false) as ignored \gset
select set_config('budget.work_collector_two', :'work_collector_two', false) as ignored \gset
reset role;
set role anon;
set request.jwt.claim.sub = '';
do $$
declare
  v_token text;
begin
  foreach v_token in array array[null, '', 'invalid', current_setting('budget.work_collector_one'),
    current_setting('budget.test_token')] loop
    begin
      perform public.withdraw_card_payment(v_token, 'sharing-test');
      raise exception 'invalid, wrong-kind or revoked token withdrew a payment';
    exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
    end;
    begin
      perform public.card_report_status(v_token, '{}');
      raise exception 'invalid, wrong-kind or revoked token reported card status';
    exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
    end;
    begin
      perform public.card_work_days(v_token, current_date);
      raise exception 'invalid, wrong-kind or revoked token read work days';
    exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
    end;
  end loop;
  foreach v_token in array array[null, '', 'invalid', current_setting('budget.sharing_card_one')] loop
    begin
      perform public.collector_put_work_days(v_token, '[]');
      raise exception 'invalid or wrong-kind token wrote work days';
    exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
    end;
  end loop;
  assert public.ingest_card_payment(current_setting('budget.sharing_card_one'), 100, '철회 시험', now(), 'other', 'sharing-test') ->> 'status' = 'added';
  assert public.ingest_card_payment(current_setting('budget.sharing_card_two'), 100, '다른 기기 시험', now(), 'other', 'sharing-test') ->> 'status' = 'added';
  assert public.ingest_card_payment(current_setting('budget.sharing_card_two'), 100, '다른 기기 시험', now(), 'other', 'other-only') ->> 'status' = 'added';
end;
$$;
reset role;
insert into public.transactions (paid_on, amount, category, payer_id, source, device_id, external_id)
select current_date, 100, 'other', member_id, 'manual', id, 'manual-test'
  from public.devices where label = '분류 시험 카드 1';
insert into public.purchase_receipts (transaction_id, source, store_label, purchased_at,
  items_total, discount_total, delivery_fee, adjust_total, paid_amount, receipt_key)
select t.id, 'lottemart', '철회 시험', now(), 120, 20, 0, 0, 100, repeat('7', 64)
  from public.transactions t join public.devices d on d.id = t.device_id
  where d.label = '분류 시험 카드 1' and t.external_id = 'sharing-test';
insert into public.purchase_items (transaction_id, line_no, kind, name, amount, applies_to)
select r.transaction_id, l.line_no, l.kind, l.name, l.amount, l.applies_to
  from public.purchase_receipts r cross join (values
    (1, 'item', '철회 품목', 120, null::integer), (2, 'discount', '철회 할인', -20, 1)
  ) l(line_no, kind, name, amount, applies_to) where r.receipt_key = repeat('7', 64);
select set_config('budget.withdraw_id', transaction_id::text, false) as ignored
  from public.purchase_receipts where receipt_key = repeat('7', 64) \gset
update public.devices set last_used_at = null where label = '분류 시험 카드 1';
set role anon;
do $$
declare
  v_token text := current_setting('budget.sharing_card_one');
begin
  assert public.withdraw_card_payment(v_token, 'other-only')::jsonb = '{"status":"missing"}';
  assert public.withdraw_card_payment(v_token, 'manual-test')::jsonb = '{"status":"missing"}';
  assert public.withdraw_card_payment(v_token, null)::jsonb = '{"status":"missing"}';
  assert public.withdraw_card_payment(v_token, 'sharing-test')::jsonb = '{"status":"removed"}';
  assert public.withdraw_card_payment(v_token, 'sharing-test')::jsonb = '{"status":"missing"}';
end;
$$;
reset role;
do $$
begin
  assert not exists (select 1 from public.transactions where id = current_setting('budget.withdraw_id')::uuid), 'payment not withdrawn';
  assert not exists (select 1 from public.purchase_receipts where transaction_id = current_setting('budget.withdraw_id')::uuid), 'withdrawal left receipt';
  assert not exists (select 1 from public.purchase_items where transaction_id = current_setting('budget.withdraw_id')::uuid), 'withdrawal left items';
  assert (select count(*) from public.transactions where external_id in ('sharing-test', 'other-only', 'manual-test')) = 3,
    'withdrawal deleted another device payment or manual payment';
  assert (select last_used_at is not null from public.devices where label = '분류 시험 카드 1'), 'withdrawal usage not recorded';
end;
$$;
set role anon;
do $$
declare
  v_token text := current_setting('budget.sharing_card_one');
begin
  assert public.ingest_card_payment(v_token, 100, '다시 공동', now(), 'other', 'sharing-test') ->> 'status' = 'added', 'withdrawn payment cannot be shared again';
  assert public.ingest_card_payment(v_token, 100, '취소 시험', now(), 'other', 'sharing-cancel', true) ->> 'status' = 'added';
  assert public.withdraw_card_payment(v_token, 'sharing-cancel')::jsonb = '{"status":"removed"}', 'negative payment not withdrawn';
end;
$$;
reset role;

-- card 상태는 허용 키만 남기며 잘못된 값은 거부 오류 대신 버립니다.
do $$
declare
  v_status jsonb;
  v_expected jsonb;
begin
  for v_status, v_expected in select * from (values
    ('{"app_version":"1.2","pending_review":3,"merchant":"discard","amount":123}'::jsonb, '{"app_version":"1.2","pending_review":3}'::jsonb),
    (jsonb_build_object('app_version', repeat('😀', 40), 'pending_review', 999), jsonb_build_object('app_version', repeat('😀', 40), 'pending_review', 999)),
    (jsonb_build_object('app_version', repeat('가', 41), 'pending_review', 0), '{"pending_review":0}'::jsonb),
    ('{"app_version":"","pending_review":3.0}', '{"app_version":"","pending_review":3}'),
    ('{"app_version":123,"pending_review":1.5}', '{}'),
    ('{"app_version":null,"pending_review":"3"}', '{}'),
    ('{"app_version":false,"pending_review":-1}', '{}'),
    ('{"app_version":{},"pending_review":1000}', '{}'),
    ('{"app_version":[],"pending_review":100000000000000000000000000000000}', '{}'),
    ('{"pending_review":true}', '{}'), ('{"pending_review":null}', '{}'),
    ('[]', '{}'), ('null', '{}'), (null, '{}'), ('"text"', '{}'), ('{}', '{}')
  ) cases(input, expected) loop
    update public.devices set last_used_at = null, status_at = null where label = '분류 시험 카드 1';
    set local role anon;
    assert public.card_report_status(current_setting('budget.sharing_card_one'), v_status)::jsonb = '{"status":"ok"}';
    reset role;
    assert (select status = v_expected and status_at = now() and last_used_at is not null
      from public.devices where label = '분류 시험 카드 1'), 'card status filtering or timestamps incorrect';
  end loop;
end;
$$;
set role authenticated;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000002';
do $$
begin
  assert public.card_report_status(current_setting('budget.sharing_card_one'), '{"pending_review":2}')::jsonb = '{"status":"ok"}';
  assert (select kind = 'card' and status = '{"pending_review":2}' and status_at is not null
    from public.devices where label = '분류 시험 카드 1'), 'partner cannot read card status';
end;
$$;
reset role;

\echo Transfer permissions, RPC authorization, withdrawal isolation/cascade and card status checks passed.

savepoint work_day_checks;
delete from public.work_days;
-- 읽기도 저장 경계 밖의 기존 행을 반환하지 않아야 합니다.
insert into public.work_days (work_date, kind)
values ((now() at time zone 'Asia/Seoul')::date - 46, 'none'),
  ((now() at time zone 'Asia/Seoul')::date + 1, 'none');
update public.devices set last_used_at = null where label = '분류 시험 카드 1';
set role anon;
do $$
declare
  v_bad jsonb;
  v_today date := (now() at time zone 'Asia/Seoul')::date;
begin
  assert public.card_work_days(current_setting('budget.sharing_card_one'), v_today - 1000)::jsonb = '[]',
    'empty read is not an array or returned outside retention';
  foreach v_bad in array array[null::jsonb, 'null'::jsonb, '{}'::jsonb, 'false'::jsonb,
    (select jsonb_agg(jsonb_build_object('work_date', v_today - n, 'kind', 'none', 'leaves', '[]'::jsonb))
      from generate_series(0, 40) n)] loop
    begin
      perform public.collector_put_work_days(current_setting('budget.work_collector_one'), v_bad);
      raise exception 'non-array or more than 40 work days accepted';
    exception when invalid_parameter_value then assert sqlerrm = 'invalid work days';
    end;
  end loop;
  assert public.collector_put_work_days(current_setting('budget.work_collector_one'), '[]')::jsonb
    = '{"status":"ok","saved":0,"skipped":0}', 'empty work batch rejected';
end;
$$;
reset role;
do $$
begin
  assert (select count(*) from public.work_days) = 2, 'invalid batch wrote work days';
  assert (select last_used_at is not null from public.devices where label = '분류 시험 카드 1'), 'empty work read usage missing';
  assert (select last_used_at is not null from public.devices where label = '근무 시험 수집기 1'), 'empty work write usage missing';
end;
$$;

savepoint max_work_batch;
set role anon;
do $$
begin
  assert public.collector_put_work_days(current_setting('budget.work_collector_one'),
    (select jsonb_agg(jsonb_build_object('work_date', (now() at time zone 'Asia/Seoul')::date - n,
      'kind', 'none', 'leaves', '[]'::jsonb)) from generate_series(0, 39) n))::jsonb
    = '{"status":"ok","saved":40,"skipped":0}', '40-day batch rejected';
  assert jsonb_array_length(public.card_work_days(current_setting('budget.sharing_card_one'), null)::jsonb) = 40,
    'null lower bound or 40-day read incorrect';
end;
$$;
reset role;
rollback to max_work_batch;

-- 날짜 순서를 섞어 전달하고 ISO 오프셋/서울 자정/익일 06시 직전/휴가 5개를 검사합니다.
set role anon;
do $$
declare
  v_today date := (now() at time zone 'Asia/Seoul')::date;
  v_result jsonb;
begin
  v_result := public.collector_put_work_days(current_setting('budget.work_collector_one'), jsonb_build_array(
    jsonb_build_object('work_date', v_today, 'kind', 'in_progress', 'start_at', v_today || 'T09:00:00+09:00', 'end_at', null, 'leaves', '[]'::jsonb),
    jsonb_build_object('work_date', v_today - 45, 'kind', 'none', 'leaves', '[{"all_day":true}]'::jsonb),
    jsonb_build_object('work_date', v_today - 2, 'kind', 'remote', 'start_at', (v_today - 2) || 'T09:00:00+09:00',
      'end_at', (v_today - 2) || 'T18:00:00+09:00', 'leaves',
      (select jsonb_agg(jsonb_build_object('start', (v_today - 2) || 'T10:00:00+09:00',
        'end', (v_today - 2) || 'T11:00:00+09:00')) from generate_series(1, 5))),
    jsonb_build_object('work_date', v_today - 3, 'kind', 'office', 'start_at', (v_today - 3) || 'T22:00:00+09:00',
      'end_at', (v_today - 2) || 'T05:59:59.999999+09:00', 'leaves', '[]'::jsonb),
    jsonb_build_object('work_date', v_today - 1, 'kind', 'office', 'start_at', (v_today - 2) || 'T15:30:00Z',
      'end_at', (v_today - 2) || 'T16:30:00Z', 'leaves', '[]'::jsonb, 'ignored', 'discard')
  ))::jsonb;
  assert v_result = '{"status":"ok","saved":5,"skipped":0}', 'valid work days rejected';
  v_result := public.card_work_days(current_setting('budget.sharing_card_one'), v_today - 1000)::jsonb;
  assert jsonb_array_length(v_result) = 5, 'work read date bounds incorrect';
  assert (select array_agg((value ->> 'work_date')::date order by ordinality)
    from jsonb_array_elements(v_result) with ordinality)
    = array[v_today - 45, v_today - 3, v_today - 2, v_today - 1, v_today], 'work days not ascending or boundary excluded';
  assert (select array_agg(key order by key) from jsonb_object_keys(v_result -> 0) key)
    = array['end_at', 'kind', 'leaves', 'read_at', 'start_at', 'work_date'], 'work read fields incorrect or device ID leaked';
  assert (v_result -> 0 -> 'start_at') = 'null'::jsonb and (v_result -> 0 -> 'end_at') = 'null'::jsonb
    and (v_result -> 0 -> 'leaves') = '[{"all_day":true}]'::jsonb, 'none work-day data incorrect';
  assert (v_result -> 1 ->> 'end_at')::timestamptz = ((v_today - 2) || 'T05:59:59.999999+09:00')::timestamptz,
    'overnight timestamp changed';
  assert (v_result -> 3 -> 'leaves') = '[]'::jsonb, 'new past work day did not keep empty leaves';
  assert jsonb_array_length(v_result -> 2 -> 'leaves') = 5, 'five valid leaves were truncated';
  assert (v_result -> 4 -> 'end_at') = 'null'::jsonb and (v_result -> 4 ->> 'kind') = 'in_progress',
    'in-progress work-day data incorrect';
  assert jsonb_array_length(public.card_work_days(current_setting('budget.sharing_card_one'), v_today - 2)::jsonb) = 3,
    'requested lower bound ignored';
  assert jsonb_array_length(public.card_work_days(current_setting('budget.sharing_card_one'), v_today)::jsonb) = 1,
    'today excluded';
  assert public.card_work_days(current_setting('budget.sharing_card_one'), v_today + 1)::jsonb = '[]', 'future read returned data';
end;
$$;
reset role;
do $$
begin
  assert (select count(*) from public.work_days where device_id = (select id from public.devices where label = '근무 시험 수집기 1')
    and read_at = now()) = 5, 'work-day provenance or read timestamp incorrect';
end;
$$;
update public.work_days set read_at = now() - interval '1 day' where work_date = (now() at time zone 'Asia/Seoul')::date;
update public.devices set last_used_at = null where label = '근무 시험 수집기 2';
set role authenticated;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000001';
do $$
begin
  assert public.collector_put_work_days(current_setting('budget.work_collector_two'), jsonb_build_array(
    jsonb_build_object('work_date', (now() at time zone 'Asia/Seoul')::date, 'kind', 'none',
      'start_at', null, 'end_at', null, 'leaves', '[]'::jsonb, 'read_at', 'ignored', 'device_id', 'ignored')
  ))::jsonb = '{"status":"ok","saved":1,"skipped":0}', 'work-day upsert failed';
  assert (public.card_work_days(current_setting('budget.sharing_card_two'), (now() at time zone 'Asia/Seoul')::date)::jsonb
    -> 0 ->> 'kind') = 'none', 'second card cannot read updated work day';
end;
$$;
reset role;
do $$
begin
  assert (select kind = 'none' and start_at is null and end_at is null and leaves = '[]'::jsonb and read_at = now()
    and device_id = (select id from public.devices where label = '근무 시험 수집기 2')
    from public.work_days where work_date = (now() at time zone 'Asia/Seoul')::date), 'upsert did not replace fields or provenance';
  assert (select count(*) from public.work_days) = 7, 'upsert duplicated a date';
  assert (select last_used_at is not null from public.devices where label = '근무 시험 수집기 2'), 'work upsert usage missing';
end;
$$;

-- 지난날의 빈 휴가 배열은 보존하고, 오늘 취소와 지난날의 새 휴가 정보는 반영합니다.
savepoint work_day_leave_updates;
set role anon;
set request.jwt.claim.sub = '';
do $$
declare
  v_today date := (now() at time zone 'Asia/Seoul')::date;
  v_result jsonb;
begin
  assert public.collector_put_work_days(current_setting('budget.work_collector_one'), jsonb_build_array(
    jsonb_build_object('work_date', v_today - 1, 'kind', 'none', 'leaves', '[{"all_day":true}]'::jsonb),
    jsonb_build_object('work_date', v_today, 'kind', 'none', 'leaves', '[{"all_day":true}]'::jsonb)
  ))::jsonb = '{"status":"ok","saved":2,"skipped":0}', 'leave fixtures rejected';
  v_result := public.card_work_days(current_setting('budget.sharing_card_one'), v_today - 1)::jsonb;
  assert jsonb_array_length(v_result) = 2
    and (v_result -> 0 -> 'leaves') = '[{"all_day":true}]'::jsonb
    and (v_result -> 1 -> 'leaves') = '[{"all_day":true}]'::jsonb, 'leave fixtures not stored';
end;
$$;
reset role;
update public.work_days set read_at = now() - interval '1 day'
  where work_date = (now() at time zone 'Asia/Seoul')::date - 1;
set role anon;
do $$
declare
  v_today date := (now() at time zone 'Asia/Seoul')::date;
  v_result jsonb;
begin
  assert public.collector_put_work_days(current_setting('budget.work_collector_two'), jsonb_build_array(
    jsonb_build_object('work_date', v_today - 1, 'kind', 'remote',
      'start_at', (v_today - 1) || 'T09:00:00+09:00', 'end_at', (v_today - 1) || 'T18:00:00+09:00', 'leaves', '[]'::jsonb),
    jsonb_build_object('work_date', v_today, 'kind', 'none', 'leaves', '[]'::jsonb)
  ))::jsonb = '{"status":"ok","saved":2,"skipped":0}', 'empty leave updates rejected';
  v_result := public.card_work_days(current_setting('budget.sharing_card_one'), v_today - 1)::jsonb;
  assert (v_result -> 0 -> 'leaves') = '[{"all_day":true}]'::jsonb, 'empty past leaves erased saved all-day leave';
  assert (v_result -> 1 -> 'leaves') = '[]'::jsonb, 'empty today leaves did not clear cancelled leave';
end;
$$;
reset role;
do $$
declare
  v_date date := (now() at time zone 'Asia/Seoul')::date - 1;
begin
  assert exists (select 1 from public.work_days where work_date = v_date
    and kind = 'remote' and start_at = (v_date || 'T09:00:00+09:00')::timestamptz
    and end_at = (v_date || 'T18:00:00+09:00')::timestamptz and read_at = now()
    and device_id = (select id from public.devices where label = '근무 시험 수집기 2')),
    'preserving past leaves prevented other fields or provenance from updating';
end;
$$;
set role anon;
do $$
declare
  v_date date := (now() at time zone 'Asia/Seoul')::date - 1;
  v_leaves jsonb := jsonb_build_array(jsonb_build_object(
    'start', v_date || 'T10:00:00+09:00', 'end', v_date || 'T12:00:00+09:00'));
begin
  assert public.collector_put_work_days(current_setting('budget.work_collector_two'), jsonb_build_array(
    jsonb_build_object('work_date', v_date, 'kind', 'remote',
      'start_at', v_date || 'T09:00:00+09:00', 'end_at', v_date || 'T18:00:00+09:00', 'leaves', v_leaves)
  ))::jsonb = '{"status":"ok","saved":1,"skipped":0}', 'nonempty past leave update rejected';
  assert (public.card_work_days(current_setting('budget.sharing_card_one'), v_date)::jsonb -> 0 -> 'leaves') = v_leaves,
    'nonempty past leaves did not replace previous leave';
end;
$$;
reset role;
rollback to work_day_leave_updates;

-- 각 잘못된 줄 뒤에 정상 줄을 붙여 배치 중단·부분 덮어쓰기를 함께 검사합니다.
set role anon;
set request.jwt.claim.sub = '';
do $$
declare
  v_today date := (now() at time zone 'Asia/Seoul')::date;
  v_date date := v_today - 11;
  v_base jsonb := jsonb_build_object('work_date', v_date, 'kind', 'office', 'start_at', v_date || 'T09:00:00+09:00',
    'end_at', v_date || 'T18:00:00+09:00', 'leaves', '[]'::jsonb);
  v_good jsonb := jsonb_build_object('work_date', v_today - 10, 'kind', 'none', 'leaves', '[]'::jsonb);
  v_bad jsonb;
  v_leave jsonb;
  v_result jsonb;
begin
  assert public.collector_put_work_days(current_setting('budget.work_collector_one'), jsonb_build_array(v_base))::jsonb
    = '{"status":"ok","saved":1,"skipped":0}';
  foreach v_bad in array array[
    'null'::jsonb, '[]'::jsonb, '"text"'::jsonb, 'false'::jsonb, '{}'::jsonb,
    v_base - 'work_date', v_base - 'kind', v_base - 'leaves', v_base - 'start_at', v_base - 'end_at',
    v_base || '{"work_date":null}', v_base || '{"work_date":20261215}',
    v_base || '{"work_date":"not-a-date"}', v_base || '{"work_date":"2026-02-30"}',
    v_base || '{"work_date":"0000-01-01"}', v_base || '{"work_date":"2026-1-01"}',
    v_base || '{"work_date":"infinity"}',
    jsonb_build_object('work_date', v_today - 46, 'kind', 'none', 'leaves', '[]'::jsonb),
    jsonb_build_object('work_date', v_today + 1, 'kind', 'none', 'leaves', '[]'::jsonb),
    v_base || '{"kind":"unknown"}', v_base || '{"kind":null}', v_base || '{"kind":1}',
    v_base || '{"start_at":null}', v_base || '{"end_at":null}',
    v_base || '{"start_at":1}', v_base || '{"end_at":true}',
    v_base || '{"start_at":"invalid"}', v_base || '{"end_at":"infinity"}',
    v_base || jsonb_build_object('start_at', v_date || 'T09:00:00'),
    v_base || jsonb_build_object('end_at', v_date || 'T18:00:00'),
    v_base || jsonb_build_object('start_at', v_date || 'T24:00:00+09:00'),
    v_base || jsonb_build_object('start_at', v_date || 'T09:00:00+99:00'),
    v_base || jsonb_build_object('start_at', (v_date - 1) || 'T23:59:59+09:00'),
    v_base || jsonb_build_object('start_at', (v_date + 1) || 'T00:00:00+09:00'),
    v_base || jsonb_build_object('end_at', v_date || 'T09:00:00+09:00'),
    v_base || jsonb_build_object('end_at', v_date || 'T08:59:59+09:00'),
    v_base || jsonb_build_object('end_at', (v_date - 1) || 'T23:59:59+09:00'),
    v_base || jsonb_build_object('end_at', (v_date + 1) || 'T06:00:00+09:00'),
    v_base || jsonb_build_object('end_at', (v_date + 1) || 'T06:00:01+09:00'),
    v_base || jsonb_build_object('end_at', (v_date + 2) || 'T01:00:00+09:00'),
    v_base || '{"kind":"remote","end_at":null}',
    v_base || '{"kind":"in_progress"}', v_base || '{"kind":"in_progress","start_at":null,"end_at":null}',
    v_base || '{"kind":"none"}', v_base || '{"kind":"none","end_at":null}',
    v_base || '{"kind":"none","start_at":null}',
    v_base || '{"leaves":null}', v_base || '{"leaves":{}}',
    v_base || jsonb_build_object('leaves', (select jsonb_agg('{"all_day":true}'::jsonb) from generate_series(1, 6)))
  ] loop
    v_result := public.collector_put_work_days(current_setting('budget.work_collector_one'), jsonb_build_array(v_bad, v_good))::jsonb;
    assert v_result = '{"status":"ok","saved":1,"skipped":1}', 'invalid work row accepted or stopped batch';
  end loop;
  foreach v_leave in array array[
    'null'::jsonb, '[]'::jsonb, '"text"'::jsonb, '{}'::jsonb,
    '{"all_day":false}'::jsonb, '{"all_day":"true"}'::jsonb, '{"all_day":true,"note":"discard"}'::jsonb,
    jsonb_build_object('start', v_date || 'T12:00:00+09:00'),
    jsonb_build_object('end', v_date || 'T13:00:00+09:00'),
    jsonb_build_object('start', null, 'end', v_date || 'T13:00:00+09:00'),
    jsonb_build_object('start', 123, 'end', v_date || 'T13:00:00+09:00'),
    jsonb_build_object('start', 'not-a-date', 'end', v_date || 'T13:00:00+09:00'),
    jsonb_build_object('start', '2026-02-30T12:00:00+09:00', 'end', v_date || 'T13:00:00+09:00'),
    jsonb_build_object('start', v_date || 'T12:00:00+09:00', 'end', 'infinity'),
    jsonb_build_object('start', v_date || 'T12:00:00', 'end', v_date || 'T13:00:00+09:00'),
    jsonb_build_object('start', v_date || 'T12:00:00+09:00', 'end', v_date || 'T13:00:00'),
    jsonb_build_object('start', v_date || 'T12:00:00+09:00', 'end', v_date || 'T12:00:00+09:00'),
    jsonb_build_object('start', v_date || 'T12:00:00+09:00', 'end', v_date || 'T11:00:00+09:00'),
    jsonb_build_object('start', v_date || 'T12:00:00+09:00', 'end', v_date || 'T13:00:00+09:00', 'note', 'discard'),
    jsonb_build_object('all_day', true, 'start', v_date || 'T12:00:00+09:00', 'end', v_date || 'T13:00:00+09:00')
  ] loop
    v_bad := v_base || jsonb_build_object('leaves', jsonb_build_array('{"all_day":true}'::jsonb, v_leave));
    assert public.collector_put_work_days(current_setting('budget.work_collector_one'), jsonb_build_array(v_good, v_bad))::jsonb
      = '{"status":"ok","saved":1,"skipped":1}', 'invalid leave accepted or rolled back valid prior row';
  end loop;
  assert public.collector_put_work_days(current_setting('budget.work_collector_one'), '[null,false,{}]')::jsonb
    = '{"status":"ok","saved":0,"skipped":3}', 'all-invalid batch counts incorrect';
end;
$$;
reset role;
do $$
declare
  v_date date := (now() at time zone 'Asia/Seoul')::date - 11;
begin
  assert (select kind = 'office' and start_at = (v_date || 'T09:00:00+09:00')::timestamptz
    and end_at = (v_date || 'T18:00:00+09:00')::timestamptz and leaves = '[]'::jsonb
    from public.work_days where work_date = v_date), 'invalid work row overwrote previous valid day';
  assert (select count(*) from public.work_days) = 9, 'skipped work row created a partial record';
end;
$$;

update public.devices set revoked_at = now() where label in ('분류 시험 카드 1', '근무 시험 수집기 1');
set role anon;
do $$
begin
  begin
    perform public.withdraw_card_payment(current_setting('budget.sharing_card_one'), 'sharing-test');
    raise exception 'revoked card withdrew payment';
  exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
  end;
  begin
    perform public.card_report_status(current_setting('budget.sharing_card_one'), '{}');
    raise exception 'revoked card reported status';
  exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
  end;
  begin
    perform public.card_work_days(current_setting('budget.sharing_card_one'), current_date);
    raise exception 'revoked card read work days';
  exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
  end;
  begin
    perform public.collector_put_work_days(current_setting('budget.work_collector_one'), '[]');
    raise exception 'revoked collector wrote work days';
  exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
  end;
end;
$$;
reset role;
rollback to work_day_checks;
\echo Work-day batch limits, date bounds, row validation, upsert, privacy and revocation checks passed.
