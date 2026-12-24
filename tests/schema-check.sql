-- 이 파일은 테스트용 auth 스키마가 있는 임시 DB에서만 실행합니다.
-- 기존 영수증의 초기값과 사진을 저장한 뒤의 재실행을 모두 확인합니다.
do $$
begin
  assert (select photo_count = 0 from public.purchase_receipts
    where transaction_id = '20000000-0000-0000-0000-000000000001'), 'legacy photo count not zero';
end;
$$;
insert into public.purchase_photos (transaction_id, line_no, image)
  values ('20000000-0000-0000-0000-000000000001', 1, '/9j/' || repeat('A', 132));
update public.purchase_receipts set photo_count = 1 where transaction_id = '20000000-0000-0000-0000-000000000001';
grant update (photo_count) on public.purchase_receipts to authenticated;
grant select (image), update (image) on public.purchase_photos to anon, authenticated, service_role;
-- 기존 6개 상점의 자동 이름 제약이 있어도 스키마 재실행으로 확장되어야 합니다.
alter table public.purchase_receipts drop constraint purchase_receipts_source_check;
alter table public.purchase_receipts
  add check (source in ('lottemart', 'coupang', 'naverpay', '11st', 'gmarket', 'auction'));
\ir ../supabase/schema.sql

begin;
select public.add_member('one@example.invalid', '하나');
select public.add_member('two@example.invalid', '둘');
select public.add_member(' ONE@example.invalid ', '하나');
do $$
begin
  assert (select count(*) from public.members) = 2, 'member upsert duplicated a member';
  assert (select total_budget = 700000 and grocery_budget = 400000 and month_start_day = 1 from public.settings), 'incorrect defaults';
  assert not has_function_privilege('anon', 'public.add_member(text,text)', 'EXECUTE'), 'anon can add member';
  assert not has_function_privilege('authenticated', 'public.add_member(text,text)', 'EXECUTE'), 'authenticated can add member';
  assert not has_function_privilege('service_role', 'public.add_member(text,text)', 'EXECUTE'), 'service role can add member';
  assert (select count(*) from pg_publication_tables where pubname = 'supabase_realtime' and tablename = 'transactions') = 1, 'realtime table missing';
  assert (select count(*) from pg_publication_tables where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'purchase_receipts') = 1, 'receipt realtime table missing';
  assert not exists (select 1 from pg_publication_tables where pubname = 'supabase_realtime'
    and schemaname = 'public' and tablename = 'purchase_photos'), 'photos must not be published';
  assert to_regprocedure('public.create_device(text)') is null, 'obsolete create_device overload remains';
  assert (select kind = 'card' and status is null and status_at is null and token_hash = 'pre-collector-test-hash'
    from public.devices where id = '10000000-0000-0000-0000-000000000001'), 'legacy device changed';
  assert (select paid_on = '2026-01-10' and paid_at is null and amount = 68480 and merchant = '롯데마트 테스트점'
    from public.transactions where external_id = 'migration-test'), 'legacy payment changed';
  assert (select paid_amount = 68480 and dismissed_at = '2026-01-10T19:00:00+09:00' and photo_count = 1
    from public.purchase_receipts where transaction_id = '20000000-0000-0000-0000-000000000001'), 'receipt lost on schema reapply';
  assert (select count(*) from public.purchase_items where transaction_id = '20000000-0000-0000-0000-000000000001') = 3,
    'items lost on schema reapply';
  assert (select image = '/9j/' || repeat('A', 132) and created_at is not null from public.purchase_photos
    where transaction_id = '20000000-0000-0000-0000-000000000001' and line_no = 1), 'photo lost on schema reapply';
  begin
    update public.purchase_receipts set photo_count = 201;
    raise exception 'invalid photo count accepted';
  exception when check_violation then null;
  end;
  assert (select count(*) from pg_constraint
    where conrelid = 'public.purchase_receipts'::regclass and contype = 'c'
      and (select attnum from pg_attribute where attrelid = 'public.purchase_receipts'::regclass
        and attname = 'source') = any(conkey)) = 1, 'receipt source check duplicated or missing after reapply';
  assert (select convalidated and pg_get_constraintdef(oid) like '%''baemin''%'
      and pg_get_constraintdef(oid) like '%''coupangeats''%'
      and pg_get_constraintdef(oid) like '%''emart''%'
    from pg_constraint where conrelid = 'public.purchase_receipts'::regclass
      and conname = 'purchase_receipts_source_check'), 'receipt sources missing after legacy reapply';
  begin
    perform public.add_member('missing@example.invalid', '없음');
    raise exception 'missing user accepted';
  exception when invalid_parameter_value then
    assert sqlerrm like '%사용자를 찾을 수 없습니다%', 'missing user error must be Korean';
  end;
end;
$$;

set role authenticated;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000001';
insert into public.transactions (paid_on, amount, merchant, category, payer_id)
  values ('2026-12-14', 1200, '직접 입력', 'other', auth.uid());
select public.create_device('테스트 폰') as test_token \gset
-- 토큰은 출력하지 않고 이 테스트 연결에서만 보관합니다.
select set_config('budget.test_token', :'test_token', false) as ignored \gset
do $$
declare
  v_before timestamptz;
begin
  assert public.is_member(), 'registered member not recognized';
  assert (select count(*) from public.members) = 2, 'member cannot read roster';
  select updated_at into v_before from public.transactions where merchant = '직접 입력';
  update public.transactions set amount = -1200 where merchant = '직접 입력';
  assert (select updated_at > v_before from public.transactions where merchant = '직접 입력'), 'updated_at did not change';
  begin
    insert into public.transactions (paid_on, amount, category, payer_id, source)
      values ('2026-12-14', 1, 'grocery', auth.uid(), 'auto');
    raise exception 'forged auto transaction accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.transactions set external_id = 'forged';
    raise exception 'external ID mutation accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.transactions set device_id = (select id from public.devices limit 1);
    raise exception 'device ID mutation accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    perform token_hash from public.devices;
    raise exception 'token hash exposed';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.devices set label = 'forged';
    raise exception 'device metadata mutation accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    insert into public.devices (member_id, label, token_hash) values (auth.uid(), 'forged', 'forged');
    raise exception 'direct device creation accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.settings set grocery_budget = 800000;
    raise exception 'grocery budget larger than total accepted';
  exception when check_violation then null;
  end;
  begin
    update public.settings set month_start_day = 29;
    raise exception 'invalid month start accepted';
  exception when check_violation then null;
  end;
end;
$$;

set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000003';
do $$
declare
  v_count integer;
begin
  assert not public.is_member(), 'outsider recognized as member';
  assert (select count(*) from public.transactions) = 0, 'outsider read transactions';
  assert (select count(*) from public.members) = 0, 'outsider read members';
  assert (select count(*) from public.settings) = 0, 'outsider read settings';
  assert (select count(id) from public.devices) = 0, 'outsider read devices';
  update public.transactions set amount = 999;
  get diagnostics v_count = row_count;
  assert v_count = 0, 'outsider modified transactions';
  delete from public.transactions;
  get diagnostics v_count = row_count;
  assert v_count = 0, 'outsider deleted transactions';
  begin
    insert into public.transactions (paid_on, amount, category, payer_id)
      values ('2026-12-14', 1, 'other', '00000000-0000-0000-0000-000000000001');
    raise exception 'outsider inserted transaction';
  exception when insufficient_privilege then null;
  end;
  begin
    perform public.create_device('outsider');
    raise exception 'outsider created a device';
  exception when insufficient_privilege then null;
  end;
end;
$$;

reset role;
set role anon;
set request.jwt.claim.sub = '';
do $$
declare
  v_result json;
begin
  begin
    perform id from public.transactions;
    raise exception 'anon read transactions';
  exception when insufficient_privilege then null;
  end;
  begin
    perform public.ingest_card_payment('invalid', 12300, '마트', now(), 'grocery', 'test-1');
    raise exception 'invalid token accepted';
  exception when invalid_authorization_specification then
    assert sqlerrm = 'invalid device code', 'incorrect invalid-token message';
  end;
  v_result := public.ingest_card_payment(current_setting('budget.test_token'), 12300, repeat('가', 105),
    '2026-12-31T15:30:00Z', 'grocery', 'test-1');
  assert v_result->>'status' = 'added' and v_result->>'id' is not null, 'payment not added';
  v_result := public.ingest_card_payment(current_setting('budget.test_token'), 12300, '마트',
    '2026-12-31T15:30:00Z', 'grocery', 'test-1');
  assert v_result->>'status' = 'duplicate', 'duplicate not ignored';
  v_result := public.ingest_card_payment(current_setting('budget.test_token'), 12300, '취소',
    '2026-12-31T15:30:00Z', 'grocery', 'test-1-cancel', true);
  assert v_result->>'status' = 'added', 'cancellation not added';
  begin
    perform public.ingest_card_payment(current_setting('budget.test_token'), 0, '마트', now(), 'grocery', 'zero');
    raise exception 'zero payment accepted';
  exception when invalid_parameter_value then null;
  end;
end;
$$;

reset role;
do $$
begin
  assert (select count(*) from public.transactions where external_id in ('test-1', 'test-1-cancel')) = 2, 'wrong number of automatic transactions';
  assert (select amount = 12300 and paid_on = '2027-01-01' and char_length(merchant) = 100
    and payer_id = '00000000-0000-0000-0000-000000000001' and created_by is null and paid_at = '2026-12-31T15:30:00Z'
    from public.transactions where external_id = 'test-1'), 'incorrect automatic payment fields';
  assert (select amount = -12300 from public.transactions where external_id = 'test-1-cancel'), 'cancellation must be negative';
  assert (select token_hash = encode(extensions.digest(current_setting('budget.test_token'), 'sha256'), 'hex')
    and last_used_at is not null and kind = 'card' from public.devices where label = '테스트 폰'), 'hash or last-used time incorrect';
  assert current_setting('budget.test_token') ~ '^[A-Za-z0-9_-]{43}$', 'token must be unpadded base64url';
end;
$$;

set role authenticated;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000002';
-- 상대방도 장부를 정정하고 기기를 해제할 수 있지만 자동 입력 식별자는 바꿀 수 없습니다.
update public.transactions set category = 'other' where external_id = 'test-1';
update public.devices set revoked_at = now();
reset role;
set role anon;
set request.jwt.claim.sub = '';
do $$
begin
  begin
    perform public.ingest_card_payment(current_setting('budget.test_token'), 1, '마트', now(), 'grocery', 'revoked');
    raise exception 'revoked token accepted';
  exception when invalid_authorization_specification then
    assert sqlerrm = 'invalid device code', 'incorrect revoked-token message';
  end;
end;
$$;
reset role;

-- 수집기 권한과 검색·입력 검사는 위 카드 입력 검사와 독립된 가짜 결제를 씁니다.
delete from public.transactions where external_id in ('test-1', 'test-1-cancel');
do $$
declare
  v_function text;
begin
  foreach v_function in array array['public.collector_pending_payments(text)',
    'public.collector_submit_purchase(text,uuid,jsonb)', 'public.collector_put_photos(text,uuid,jsonb)',
    'public.collector_report_status(text,jsonb)'] loop
    assert has_function_privilege('anon', v_function, 'EXECUTE'), 'anon collector RPC grant missing';
    assert has_function_privilege('authenticated', v_function, 'EXECUTE'), 'authenticated collector RPC grant missing';
    assert not has_function_privilege('service_role', v_function, 'EXECUTE'), 'service role can execute collector RPC';
    assert (select prosecdef and proconfig = array['search_path=""']
      from pg_proc where oid = v_function::regprocedure), 'collector RPC must be definer with empty search path';
    assert not exists (select 1 from pg_proc p, lateral aclexplode(p.proacl) a
      where p.oid = v_function::regprocedure and a.grantee = 0 and a.privilege_type = 'EXECUTE'), 'PUBLIC can execute collector RPC';
  end loop;
  assert not has_function_privilege('anon', 'public.create_device(text,text)', 'EXECUTE'), 'anon can create devices';
  assert not has_function_privilege('service_role', 'public.create_device(text,text)', 'EXECUTE'), 'service role can create devices';
  assert (select bool_and(relrowsecurity) from pg_class
    where oid in ('public.purchase_receipts'::regclass, 'public.purchase_items'::regclass,
      'public.purchase_photos'::regclass)), 'purchase RLS missing';
  assert not has_any_column_privilege('anon', 'public.purchase_photos', 'SELECT,INSERT,UPDATE'), 'anon photo grant remains';
  assert not has_any_column_privilege('service_role', 'public.purchase_photos', 'SELECT,INSERT,UPDATE'), 'service photo grant remains';
  assert not has_any_column_privilege('authenticated', 'public.purchase_photos', 'INSERT,UPDATE'), 'member can write photos';
  assert not has_table_privilege('authenticated', 'public.purchase_photos', 'DELETE,TRUNCATE'), 'member can delete photos';
end;
$$;

set role authenticated;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000001';
select public.create_device('수집 시험 카드') as card_token \gset
select public.create_device(p_label => '수집 시험 태블릿', p_kind => 'collector') as collector_token \gset
select public.create_device('다른 시험 수집기', 'collector') as other_collector_token \gset
select set_config('budget.card_token', :'card_token', false) as ignored \gset
select set_config('budget.collector_token', :'collector_token', false) as ignored \gset
select set_config('budget.other_collector_token', :'other_collector_token', false) as ignored \gset
do $$
begin
  assert (select kind = 'card' from public.devices where label = '수집 시험 카드'), 'default device kind changed';
  assert (select kind = 'collector' and status is null and status_at is null from public.devices where label = '수집 시험 태블릿'),
    'collector device fields incorrect';
  begin
    perform public.create_device('잘못된 종류', 'other');
    raise exception 'invalid device kind accepted';
  exception when invalid_parameter_value then null;
  end;
  begin
    perform public.create_device('잘못된 종류', null);
    raise exception 'null device kind accepted';
  exception when invalid_parameter_value then null;
  end;
  begin
    update public.devices set kind = 'collector';
    raise exception 'device kind mutation accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.devices set status = '{}', status_at = now();
    raise exception 'direct status mutation accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.transactions set paid_at = now();
    raise exception 'direct payment timestamp mutation accepted';
  exception when insufficient_privilege then null;
  end;
end;
$$;
reset role;

insert into public.transactions (id, paid_on, paid_at, amount, merchant, category, payer_id, source, device_id, external_id)
select ('30000000-0000-0000-0000-' || lpad(n::text, 12, '0'))::uuid,
  (now() at time zone 'Asia/Seoul')::date,
  case n when 2 then now() - interval '1 hour' when 5 then now() - interval '36 days'
    when 6 then null when 7 then now() + interval '1 second' when 10 then now() - interval '35 days'
    when 11 then now() when 13 then now() - interval '34 days' else now() - interval '2 hours' end,
  case n when 2 then 11950 when 4 then -68480 else 68480 end,
  case n when 2 then '테스트 브랜드스토어' else '롯데마트 테스트점' end, 'grocery',
  '00000000-0000-0000-0000-000000000001', case n when 3 then 'manual' else 'auto' end,
  case when n <> 3 then (select id from public.devices where label = '수집 시험 카드') end,
  case when n <> 3 then 'collector-fixture-' || n end
from generate_series(1, 13) n;

insert into public.purchase_receipts (transaction_id, device_id, source, store_label, purchased_at,
  items_total, discount_total, delivery_fee, adjust_total, paid_amount, receipt_key, dismissed_at)
select id, (select id from public.devices where label = '수집 시험 태블릿'), 'lottemart', merchant, paid_at,
  90480, 21994, 0, -6, 68480, repeat(case external_id when 'collector-fixture-8' then '8' else '9' end, 64),
  case external_id when 'collector-fixture-9' then now() end
from public.transactions where external_id in ('collector-fixture-8', 'collector-fixture-9');
insert into public.purchase_items (transaction_id, line_no, kind, name, amount, applies_to)
select t.id, l.line_no, l.kind, l.name, l.amount, l.applies_to
from public.transactions t cross join (values
  (1, 'item', '테스트 품목 합계', 90480, null::integer),
  (2, 'discount', '테스트 할인 합계', -21994, 1), (3, 'adjust', '단수할인', -6, null)
) l(line_no, kind, name, amount, applies_to)
where t.external_id in ('collector-fixture-8', 'collector-fixture-9');

-- 날짜는 실행일 기준으로 옮기고, 금액·가게는 설계서의 가짜 표본만 사용합니다.
select set_config('budget.receipt', jsonb_build_object(
  'source', 'lottemart', 'store_label', '롯데마트 테스트점', 'purchased_at', now() - interval '2 hours',
  'items_total', 90480, 'discount_total', 21994, 'delivery_fee', 0, 'adjust_total', -6, 'paid_amount', 68480,
  'receipt_key', repeat('a', 64), 'lines', jsonb_build_array(
    jsonb_build_object('line_no', 1, 'kind', 'item', 'name', '테스트 품목 합계', 'unit_price', 90480, 'quantity', 1, 'amount', 90480),
    jsonb_build_object('line_no', 2, 'kind', 'discount', 'name', '테스트 할인 합계', 'amount', -21994, 'applies_to', 1),
    jsonb_build_object('line_no', 3, 'kind', 'adjust', 'name', '단수할인', 'amount', -6)
  ))::text, false) as ignored \gset

set role anon;
set request.jwt.claim.sub = '';
do $$
declare
  v_token text;
  v_pending jsonb;
begin
  foreach v_token in array array[current_setting('budget.card_token'), 'invalid', null] loop
    begin
      perform public.collector_pending_payments(v_token);
      raise exception 'invalid collector token accepted for pending';
    exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
    end;
    begin
      perform public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000001', current_setting('budget.receipt')::jsonb);
      raise exception 'invalid collector token accepted for submit';
    exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
    end;
    begin
      perform public.collector_put_photos(v_token, '30000000-0000-0000-0000-000000000008', '[{}]');
      raise exception 'invalid collector token accepted for photos';
    exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
    end;
    begin
      perform public.collector_report_status(v_token, '{}');
      raise exception 'invalid collector token accepted for status';
    exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
    end;
  end loop;
  begin
    perform public.ingest_card_payment(current_setting('budget.collector_token'), 68480, '롯데마트 테스트점', now(), 'grocery', 'wrong-kind');
    raise exception 'collector token accepted for card ingestion';
  exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
  end;
  begin
    perform transaction_id from public.purchase_receipts;
    raise exception 'anon read receipts';
  exception when insufficient_privilege then null;
  end;
  begin
    perform transaction_id from public.purchase_items;
    raise exception 'anon read items';
  exception when insufficient_privilege then null;
  end;
  begin
    perform image from public.purchase_photos;
    raise exception 'anon read photos';
  exception when insufficient_privilege then null;
  end;
  v_pending := public.collector_pending_payments(current_setting('budget.collector_token'))::jsonb;
  assert jsonb_array_length(v_pending) = 6, 'pending filters failed';
  assert (select array_agg(value ->> 'id' order by ordinality) from jsonb_array_elements(v_pending) with ordinality) = array[
    '30000000-0000-0000-0000-000000000011', '30000000-0000-0000-0000-000000000002',
    '30000000-0000-0000-0000-000000000001', '30000000-0000-0000-0000-000000000012',
    '30000000-0000-0000-0000-000000000013', '30000000-0000-0000-0000-000000000010'], 'pending bounds or order failed';
  assert (select array_agg(key order by key) from jsonb_object_keys(v_pending -> 0) key) = array['amount', 'id', 'merchant', 'paid_at'],
    'pending returned unexpected fields';
end;
$$;
reset role;

savepoint pending_limit;
insert into public.transactions (id, paid_on, paid_at, amount, merchant, category, payer_id, source)
select ('40000000-0000-0000-0000-' || lpad(n::text, 12, '0'))::uuid, current_date,
  now() - interval '2 days' + n * interval '1 second', 68480, '롯데마트 테스트점', 'grocery',
  '00000000-0000-0000-0000-000000000001', 'auto' from generate_series(1, 210) n;
set role anon;
do $$
declare
  v_pending jsonb := public.collector_pending_payments(current_setting('budget.collector_token'))::jsonb;
begin
  assert jsonb_array_length(v_pending) = 200, 'pending limit failed';
  assert v_pending -> 0 ->> 'id' = '30000000-0000-0000-0000-000000000011', 'newest pending payment missing';
  assert v_pending -> 199 ->> 'id' = '40000000-0000-0000-0000-000000000015', 'pending limit is not newest first';
end;
$$;
reset role;
rollback to pending_limit;

set role anon;
do $$
declare
  v_token text := current_setting('budget.collector_token');
  v_receipt jsonb := current_setting('budget.receipt')::jsonb;
  v_bad jsonb;
  v_n integer;
begin
  assert public.collector_submit_purchase(v_token, null, v_receipt)::jsonb = '{"status":"not_found"}', 'null payment accepted';
  assert public.collector_submit_purchase(v_token, 'ffffffff-ffff-ffff-ffff-ffffffffffff', v_receipt)::jsonb = '{"status":"not_found"}',
    'missing payment accepted';
  for v_n in 3..7 loop
    assert public.collector_submit_purchase(v_token, ('30000000-0000-0000-0000-' || lpad(v_n::text, 12, '0'))::uuid, v_receipt)::jsonb
      = '{"status":"not_found"}', 'ineligible payment accepted';
  end loop;
  foreach v_bad in array array[
    null::jsonb, 'null'::jsonb, '[]'::jsonb, '{}'::jsonb,
    v_receipt - 'source', v_receipt - 'paid_amount', v_receipt - 'lines',
    v_receipt || '{"source":"unknown"}', v_receipt || '{"store_label":" "}',
    v_receipt || jsonb_build_object('store_label', repeat('가', 101)),
    v_receipt || '{"receipt_key":"not-a-hash"}', v_receipt || jsonb_build_object('receipt_key', repeat('A', 64)),
    v_receipt || '{"purchased_at":"invalid-date"}', v_receipt || '{"purchased_at":"infinity"}',
    v_receipt || jsonb_build_object('purchased_at', now() - interval '59 minutes 59 seconds'),
    v_receipt || jsonb_build_object('purchased_at', now() - interval '3 hours 1 second'),
    v_receipt || '{"paid_amount":68481}', v_receipt || '{"paid_amount":"68480"}',
    v_receipt || '{"items_total":90481}', v_receipt || '{"discount_total":23668}',
    v_receipt || '{"delivery_fee":1}', v_receipt || '{"adjust_total":-2}',
    v_receipt || '{"items_total":90481,"discount_total":23668}',
    v_receipt || '{"items_total":2147483648}', v_receipt || '{"items_total":90480.5}',
    v_receipt || '{"lines":null}', v_receipt || '{"lines":{}}', v_receipt || '{"lines":[]}',
    v_receipt || jsonb_build_object('lines', (select jsonb_agg(v_receipt -> 'lines' -> 0) from generate_series(1, 201))),
    jsonb_set(v_receipt, '{lines,0}', 'null'), jsonb_set(v_receipt, '{lines,0}', '"raw-test-text"'),
    jsonb_set(v_receipt, '{lines,0,line_no}', '0'), jsonb_set(v_receipt, '{lines,0,line_no}', '201'),
    jsonb_set(v_receipt, '{lines,0,line_no}', '2'), jsonb_set(v_receipt, '{lines,0,line_no}', '"1"'),
    jsonb_set(v_receipt, '{lines,0,kind}', '"unknown"'), jsonb_set(v_receipt, '{lines,0,name}', '" "'),
    jsonb_set(v_receipt, '{lines,0,name}', to_jsonb(repeat('가', 201))),
    jsonb_set(v_receipt, '{lines,0,amount}', '-90480'), jsonb_set(v_receipt, '{lines,1,amount}', '21994'),
    jsonb_set(v_receipt, '{lines,0,amount}', '90479'), jsonb_set(v_receipt, '{lines,0,amount}', '90480.5'),
    jsonb_set(v_receipt, '{lines,0,unit_price}', '2147483648'), jsonb_set(v_receipt, '{lines,0,unit_price}', '"90480"'),
    jsonb_set(v_receipt, '{lines,0,quantity}', '0'), jsonb_set(v_receipt, '{lines,0,quantity}', '10000'),
    jsonb_set(v_receipt, '{lines,0,quantity}', 'true'), jsonb_set(v_receipt, '{lines,1,quantity}', '1'),
    jsonb_set(v_receipt, '{lines,1,unit_price}', '1'), jsonb_set(v_receipt, '{lines,0,applies_to}', '1'),
    jsonb_set(v_receipt, '{lines,1,applies_to}', '3'), jsonb_set(v_receipt, '{lines,1,applies_to}', '200'),
    jsonb_set(v_receipt, '{lines,1,applies_to}', '0'), jsonb_set(v_receipt, '{lines,1,applies_to}', '"1"')
  ] loop
    assert public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000001', v_bad)::jsonb = '{"status":"mismatch"}',
      'invalid receipt accepted or returned input';
  end loop;
end;
$$;
reset role;
do $$
begin
  assert not exists (select 1 from public.purchase_receipts where transaction_id = '30000000-0000-0000-0000-000000000001'),
    'failed receipt left a partial header';
  assert not exists (select 1 from public.purchase_items where transaction_id = '30000000-0000-0000-0000-000000000001'),
    'failed receipt left partial lines';
end;
$$;

-- 배달앱 영수증도 CHECK와 RPC를 통과하며, 기존 검사에는 영향을 주지 않습니다.
savepoint delivery_sources;
set role anon;
do $$
declare
  v_source text;
  v_transaction_id uuid;
  v_key text;
begin
  for v_source, v_transaction_id, v_key in select * from (values
    ('baemin', '30000000-0000-0000-0000-000000000001'::uuid, repeat('b', 64)),
    ('coupangeats', '30000000-0000-0000-0000-000000000012'::uuid, repeat('c', 64))
  ) as stores(source, transaction_id, receipt_key) loop
    assert public.collector_submit_purchase(current_setting('budget.collector_token'), v_transaction_id,
      current_setting('budget.receipt')::jsonb || jsonb_build_object('source', v_source, 'receipt_key', v_key))::jsonb
      = '{"status":"added"}', 'delivery receipt source rejected';
  end loop;
end;
$$;
reset role;
rollback to delivery_sources;

set role anon;
do $$
declare
  v_token text := current_setting('budget.collector_token');
  v_receipt jsonb := current_setting('budget.receipt')::jsonb;
  v_naver jsonb;
begin
  -- 알 수 없는 칸은 저장하지 않고 서버가 기기·결제 ID와 생성 시각을 정합니다.
  assert public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000001',
    v_receipt || jsonb_build_object('purchased_at', now() - interval '3 hours', 'device_id', 'ignored',
      'transaction_id', 'ignored', 'dismissed_at', now(), 'created_at', 'ignored'))::jsonb = '{"status":"added"}',
    'valid receipt at negative 60-minute boundary rejected';
  assert public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000001', v_receipt)::jsonb = '{"status":"duplicate"}',
    'same payment receipt duplicated';
  assert public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000012', v_receipt)::jsonb = '{"status":"duplicate"}',
    'receipt key reused for another payment';
  assert public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000012',
    v_receipt || jsonb_build_object('receipt_key', repeat('b', 64), 'purchased_at', now() - interval '1 hour'))::jsonb = '{"status":"added"}',
    'valid receipt at positive 60-minute boundary rejected';
  v_naver := jsonb_build_object('source', 'naverpay', 'store_label', '테스트 브랜드스토어',
    'purchased_at', now() - interval '1 hour', 'items_total', 16610, 'discount_total', 4660,
    'delivery_fee', 0, 'adjust_total', 0, 'paid_amount', 11950, 'receipt_key', repeat('c', 64),
    'lines', jsonb_build_array(
      jsonb_build_object('line_no', 2, 'kind', 'discount', 'name', '쿠폰할인', 'amount', -4660, 'applies_to', 1),
      jsonb_build_object('line_no', 1, 'kind', 'item', 'name', '테스트 라면 묶음(120g X 20개)', 'amount', 16610, 'unit_price', null, 'quantity', null),
      jsonb_build_object('line_no', 3, 'kind', 'delivery', 'name', '배송비', 'amount', 0)));
  assert public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000002', v_naver)::jsonb = '{"status":"added"}',
    'naver receipt with out-of-order lines and nullable item fields rejected';
  assert public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000010',
    v_receipt || jsonb_build_object('receipt_key', repeat('d', 64), 'purchased_at', now() - interval '35 days'))::jsonb = '{"status":"added"}',
    'exactly 35-day-old payment rejected';
  assert public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000005',
    v_receipt || jsonb_build_object('purchased_at', now() - interval '36 days'))::jsonb = '{"status":"not_found"}',
    '36-day-old payment accepted';
  assert public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000013',
    v_receipt || jsonb_build_object('source', 'emart', 'store_label', '시험 가게', 'receipt_key', repeat('6', 64),
      'purchased_at', now() - interval '34 days', 'photo_count', 100,
      'lines', (v_receipt -> 'lines') || '[{"line_no":7,"kind":"item","name":"시험 증정품","amount":0}]'::jsonb
    ))::jsonb = '{"status":"added"}', '34-day-old emart receipt rejected';
  v_receipt := v_receipt || jsonb_build_object('receipt_key', repeat('f', 64), 'purchased_at', now(),
    'lines', (v_receipt -> 'lines') || (select jsonb_agg(jsonb_build_object(
      'line_no', n, 'kind', 'adjust', 'name', '테스트 조정', 'amount', 0)) from generate_series(4, 200) n));
  assert public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000011', v_receipt)::jsonb = '{"status":"added"}',
    '200-line receipt rejected';
  assert public.collector_pending_payments(v_token)::jsonb = '[]', 'handled or dismissed receipts returned to pending';
end;
$$;
reset role;
do $$
begin
  assert (select paid_amount = 68480 and items_total = 90480 and discount_total = 21994 and adjust_total = -6
    and dismissed_at is null and created_at = now() and device_id = (select id from public.devices where label = '수집 시험 태블릿')
    from public.purchase_receipts where transaction_id = '30000000-0000-0000-0000-000000000001'), 'stored receipt fields incorrect';
  assert (select count(*) = 3 and sum(amount) = 68480 from public.purchase_items
    where transaction_id = '30000000-0000-0000-0000-000000000001'), 'stored lines incorrect';
  assert (select count(*) from public.purchase_items where transaction_id = '30000000-0000-0000-0000-000000000011') = 200,
    'receipt lines truncated';
  assert (select source = 'emart' and photo_count = 0 from public.purchase_receipts
    where transaction_id = '30000000-0000-0000-0000-000000000013'), 'incorrect store or forged photo count';
  assert (select token_hash = encode(extensions.digest(current_setting('budget.collector_token'), 'sha256'), 'hex')
    and last_used_at is not null from public.devices where label = '수집 시험 태블릿'), 'collector hash or usage timestamp incorrect';
end;
$$;

-- 실제 사진 대신 JPEG 시작 바이트 뒤에 0을 채운 시험값으로 크기와 줄 번호를 확인합니다.
update public.devices set last_used_at = null where label = '수집 시험 태블릿';
set role anon;
do $$
declare
  v_token text := current_setting('budget.collector_token');
  v_id uuid := '30000000-0000-0000-0000-000000000013';
  v_small text := '/9j/' || repeat('A', 130) || '=='; -- 100바이트
  v_large text := '/9j/' || repeat('A', 53330) || '=='; -- 40000바이트
  v_good jsonb := jsonb_build_object('line_no', 1, 'image', v_small);
  v_bad jsonb;
begin
  assert public.collector_put_photos(current_setting('budget.other_collector_token'), v_id, jsonb_build_array(v_good))::jsonb
    = '{"status":"not_found"}', 'another collector attached a photo';
  assert public.collector_put_photos(v_token, '30000000-0000-0000-0000-000000000003', jsonb_build_array(v_good))::jsonb
    = '{"status":"not_found"}', 'missing receipt accepted';
  foreach v_bad in array array[null::jsonb, 'null'::jsonb, '{}'::jsonb, '[]'::jsonb,
    (select jsonb_agg(v_good) from generate_series(1, 51))] loop
    assert public.collector_put_photos(v_token, v_id, v_bad)::jsonb = '{"status":"invalid"}', 'invalid photo array accepted';
  end loop;
  v_bad := jsonb_build_array(
    null, 1, 'invalid', '{}'::jsonb, v_good - 'image', v_good - 'line_no',
    v_good || '{"line_no":"1"}', v_good || '{"line_no":1.5}', v_good || '{"line_no":2147483648}',
    v_good || '{"line_no":2}', v_good || '{"line_no":3}', v_good || '{"line_no":4}',
    v_good || '{"image":null}', v_good || '{"image":42}',
    v_good || jsonb_build_object('image', '/9j/' || repeat('A', 128)),
    v_good || jsonb_build_object('image', '/9j/' || repeat('A', 53331) || '='),
    v_good || jsonb_build_object('image', repeat('A', 136)),
    v_good || jsonb_build_object('image', 'data:image/jpeg;base64,' || v_small),
    v_good || jsonb_build_object('image', v_small || E'\n\n\n\n'),
    v_good || jsonb_build_object('image', '/9j/====' || repeat('A', 128)),
    v_good || jsonb_build_object('image', v_small || '!'));
  assert public.collector_put_photos(v_token, v_id, v_bad)::jsonb =
    jsonb_build_object('status', 'ok', 'saved', 0, 'skipped', jsonb_array_length(v_bad)),
    'an invalid photo was stored';
  assert public.collector_put_photos(v_token, v_id, v_bad || jsonb_build_array(
    v_good, v_good || '{"image":"/9j/"}', jsonb_build_object('line_no', 1, 'image', v_large),
    jsonb_build_object('line_no', 7, 'image', v_large)))::jsonb =
    jsonb_build_object('status', 'ok', 'saved', 2, 'skipped', jsonb_array_length(v_bad) + 2),
    'bad or duplicate photo prevented partial save';
  assert public.collector_put_photos(v_token, '30000000-0000-0000-0000-000000000001',
    (select jsonb_agg(v_good) from generate_series(1, 50)))::jsonb = '{"status":"ok","saved":1,"skipped":49}',
    '50-photo batch rejected or duplicate lines counted twice';
end;
$$;
reset role;
do $$
declare
  v_id uuid := '30000000-0000-0000-0000-000000000013';
begin
  assert (select last_used_at is not null from public.devices where label = '수집 시험 태블릿'), 'photo use not recorded';
  assert (select photo_count = 2 from public.purchase_receipts where transaction_id = v_id), 'wrong photo count';
  assert (select array_agg(octet_length(decode(image, 'base64')) order by line_no) from public.purchase_photos
    where transaction_id = v_id) = array[100, 40000], 'photo boundaries, order or first valid photo incorrect';
  assert public.collector_put_photos(current_setting('budget.collector_token'), v_id,
    jsonb_build_array(jsonb_build_object('line_no', 1, 'image', '/9j/' || repeat('B', 132))))::jsonb
    = '{"status":"ok","saved":1,"skipped":0}', 'photo replacement rejected';
  assert (select photo_count = 2 from public.purchase_receipts where transaction_id = v_id), 'replacement changed photo count';
  assert (select image = '/9j/' || repeat('B', 132) from public.purchase_photos
    where transaction_id = v_id and line_no = 1), 'photo not replaced';
end;
$$;

set role anon;
do $$
declare
  v_token text := current_setting('budget.collector_token');
  v_bad jsonb;
  v_limit jsonb := jsonb_build_object('note', repeat('x', 4084));
begin
  assert octet_length(v_limit::text) = 4096, 'status boundary fixture is incorrect';
  assert public.collector_report_status(v_token, v_limit)::jsonb = '{"status":"ok"}', '4096-byte status rejected';
  assert public.collector_report_status(v_token,
    '{"app_version":"0.1.0","pending":0,"unreadable":0,"screen_locked":true,"stores":{"lottemart":{"enabled":true,"state":"ok","last_ok_at":null,"note":"테스트"}}}')::jsonb
    = '{"status":"ok"}', 'valid status rejected';
  foreach v_bad in array array[null::jsonb, 'null'::jsonb, '[]'::jsonb,
    jsonb_build_object('note', repeat('x', 4085)), jsonb_build_object('note', repeat('가', 1400)),
    '{"stores":[]}'::jsonb, '{"stores":{"lottemart":{"state":"unknown"}}}'::jsonb,
    '{"stores":{"lottemart":null}}'::jsonb] loop
    begin
      perform public.collector_report_status(v_token, v_bad);
      raise exception 'invalid or oversized collector status accepted';
    exception when invalid_parameter_value then assert sqlerrm = 'invalid collector status', 'status error exposed input';
    end;
  end loop;
end;
$$;
reset role;

set role authenticated;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000002';
do $$
declare
  v_column text;
begin
  assert (select count(*) from public.purchase_receipts) > 0, 'member cannot read receipts';
  assert (select count(*) from public.purchase_items) > 0, 'member cannot read items';
  assert (select count(image) from public.purchase_photos
    where transaction_id = '30000000-0000-0000-0000-000000000001') = 1, 'member cannot read photos';
  assert (select status ->> 'app_version' = '0.1.0' and status_at is not null and last_used_at is not null
    from public.devices where label = '수집 시험 태블릿'), 'member cannot read collector status or invalid status overwrote it';
  assert (select kind = 'collector' and status -> 'screen_locked' = 'true'::jsonb
    from public.devices where label = '수집 시험 태블릿'), 'screen_locked boolean was not preserved for collector device';
  foreach v_column in array array['transaction_id', 'device_id', 'source', 'store_label', 'purchased_at',
    'items_total', 'discount_total', 'delivery_fee', 'adjust_total', 'paid_amount', 'receipt_key', 'created_at', 'photo_count'] loop
    assert not has_column_privilege('public.purchase_receipts', v_column, 'UPDATE'), 'member can edit receipt metadata';
  end loop;
  assert has_column_privilege('public.purchase_receipts', 'dismissed_at', 'UPDATE'), 'dismiss permission missing';
  begin
    insert into public.purchase_receipts (transaction_id) values ('30000000-0000-0000-0000-000000000003');
    raise exception 'direct receipt insert accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    insert into public.purchase_items (transaction_id, line_no, kind, name, amount)
      values ('30000000-0000-0000-0000-000000000001', 4, 'item', '테스트 품목', 0);
    raise exception 'direct item insert accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.purchase_receipts set store_label = '다른 가게';
    raise exception 'receipt metadata update accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.purchase_items set amount = 0;
    raise exception 'item update accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    delete from public.purchase_receipts;
    raise exception 'direct receipt delete accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    delete from public.purchase_items;
    raise exception 'direct item delete accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    insert into public.purchase_photos (transaction_id, line_no, image)
      values ('30000000-0000-0000-0000-000000000012', 1, '/9j/' || repeat('A', 132));
    raise exception 'direct photo insert accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.purchase_photos set image = '/9j/' || repeat('A', 132);
    raise exception 'direct photo update accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    delete from public.purchase_photos;
    raise exception 'direct photo delete accepted';
  exception when insufficient_privilege then null;
  end;
  begin
    update public.purchase_receipts set photo_count = 0;
    raise exception 'member changed photo count';
  exception when insufficient_privilege then null;
  end;
  update public.purchase_receipts set dismissed_at = now() where transaction_id = '30000000-0000-0000-0000-000000000001';
  assert (select dismissed_at = now() from public.purchase_receipts where transaction_id = '30000000-0000-0000-0000-000000000001'),
    'member cannot dismiss receipt';
  assert public.collector_submit_purchase(current_setting('budget.collector_token'),
    '30000000-0000-0000-0000-000000000001', current_setting('budget.receipt')::jsonb)::jsonb = '{"status":"duplicate"}',
    'dismissed receipt collected again';
  assert public.collector_pending_payments(current_setting('budget.collector_token'))::jsonb = '[]', 'dismissed receipt is pending';
  assert public.collector_put_photos(current_setting('budget.collector_token'), '30000000-0000-0000-0000-000000000001',
    jsonb_build_array(jsonb_build_object('line_no', 1, 'image', '/9j/' || repeat('A', 132))))::jsonb
    = '{"status":"not_found"}', 'dismissed receipt accepted photos';
end;
$$;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000003';
do $$
declare
  v_count integer;
begin
  assert (select count(*) from public.purchase_receipts) = 0, 'outsider read receipts';
  assert (select count(*) from public.purchase_items) = 0, 'outsider read items';
  assert (select count(*) from public.purchase_photos) = 0, 'outsider read photos';
  update public.purchase_receipts set dismissed_at = now();
  get diagnostics v_count = row_count;
  assert v_count = 0, 'outsider dismissed receipt';
end;
$$;
set request.jwt.claim.sub = '00000000-0000-0000-0000-000000000002';
delete from public.transactions where id = '30000000-0000-0000-0000-000000000001';
update public.devices set revoked_at = now() where label = '수집 시험 태블릿';
reset role;
do $$
begin
  assert not exists (select 1 from public.purchase_receipts where transaction_id = '30000000-0000-0000-0000-000000000001'),
    'receipt did not cascade on payment delete';
  assert not exists (select 1 from public.purchase_items where transaction_id = '30000000-0000-0000-0000-000000000001'),
    'items did not cascade on payment delete';
  assert not exists (select 1 from public.purchase_photos where transaction_id = '30000000-0000-0000-0000-000000000001'),
    'photos did not cascade on payment delete';
end;
$$;
set role anon;
do $$
declare
  v_token text := current_setting('budget.collector_token');
begin
  begin
    perform public.collector_pending_payments(v_token);
    raise exception 'revoked collector read pending payments';
  exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
  end;
  begin
    perform public.collector_submit_purchase(v_token, '30000000-0000-0000-0000-000000000012', current_setting('budget.receipt')::jsonb);
    raise exception 'revoked collector submitted receipt';
  exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
  end;
  begin
    perform public.collector_put_photos(v_token, '30000000-0000-0000-0000-000000000013', '[{}]');
    raise exception 'revoked collector attached a photo';
  exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
  end;
  begin
    perform public.collector_report_status(v_token, '{}');
    raise exception 'revoked collector reported status';
  exception when invalid_authorization_specification then assert sqlerrm = 'invalid device code';
  end;
end;
$$;
reset role;
delete from public.devices where label = '수집 시험 태블릿';
do $$
begin
  assert (select device_id is null from public.purchase_receipts where transaction_id = '30000000-0000-0000-0000-000000000012'),
    'receipt not preserved on device delete';
end;
$$;
\ir sharing-check.sql
rollback;
\echo SQL migration, permission, ingestion, collector, transfers, withdrawal, status and work-day checks passed.
