-- 이 파일은 테스트용 auth 스키마가 있는 임시 DB에서만 실행합니다.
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
  assert (select count(*) from public.transactions where source = 'auto') = 2, 'wrong number of automatic transactions';
  assert (select amount = 12300 and paid_on = '2027-01-01' and char_length(merchant) = 100
    and payer_id = '00000000-0000-0000-0000-000000000001' and created_by is null
    from public.transactions where external_id = 'test-1'), 'incorrect automatic payment fields';
  assert (select amount = -12300 from public.transactions where external_id = 'test-1-cancel'), 'cancellation must be negative';
  assert (select token_hash = encode(extensions.digest(current_setting('budget.test_token'), 'sha256'), 'hex')
    and last_used_at is not null from public.devices), 'hash or last-used time incorrect';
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
rollback;
\echo SQL permission, ingestion, duplicate and revocation checks passed.
