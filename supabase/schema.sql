-- 공동생활비 장부의 표, 접근 권한, 기기 연결 및 카드 결제 입력 함수를 만듭니다.
-- Supabase SQL 편집기에서 실행하세요. 다시 실행해도 기존 장부는 보존됩니다.
-- 실행 후, Auth에 두 사람의 계정을 먼저 만든 뒤 아래 명령을 각각 실행하세요.
-- select public.add_member('첫 번째 이메일', '첫 번째 이름');
-- select public.add_member('두 번째 이메일', '두 번째 이름');

begin;

create schema if not exists extensions;
create extension if not exists pgcrypto with schema extensions;

create table if not exists public.members (
  user_id uuid primary key references auth.users(id),
  display_name text not null check (char_length(btrim(display_name)) between 1 and 100),
  created_at timestamptz not null default now()
);

create table if not exists public.settings (
  id integer primary key default 1 check (id = 1),
  total_budget integer not null default 700000 check (total_budget >= 0),
  grocery_budget integer not null default 400000 check (grocery_budget >= 0 and grocery_budget <= total_budget),
  month_start_day integer not null default 1 check (month_start_day between 1 and 28)
);
insert into public.settings (id) values (1) on conflict (id) do nothing;

create table if not exists public.devices (
  id uuid primary key default gen_random_uuid(),
  member_id uuid not null references public.members(user_id),
  label text not null check (char_length(btrim(label)) between 1 and 100),
  token_hash text not null unique,
  created_at timestamptz not null default now(),
  last_used_at timestamptz,
  revoked_at timestamptz
);
alter table public.devices
  add column if not exists kind text not null default 'card' check (kind in ('card', 'collector')),
  add column if not exists status jsonb,
  add column if not exists status_at timestamptz;

create table if not exists public.transactions (
  id uuid primary key default gen_random_uuid(),
  paid_on date not null,
  amount integer not null check (amount <> 0),
  merchant text not null default '' check (char_length(merchant) <= 100),
  category text not null check (category in ('grocery', 'other')),
  payer_id uuid not null references public.members(user_id),
  source text not null default 'manual' check (source in ('auto', 'manual')),
  device_id uuid references public.devices(id) on delete set null,
  external_id text,
  created_by uuid default auth.uid() references auth.users(id),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (device_id, external_id)
);
alter table public.transactions add column if not exists paid_at timestamptz;
create index if not exists transactions_paid_on_created_at_idx
  on public.transactions (paid_on desc, created_at desc);
create index if not exists transactions_payer_id_idx on public.transactions (payer_id);
create index if not exists devices_member_id_idx on public.devices (member_id);

create table if not exists public.transfers (
  id uuid primary key default gen_random_uuid(),
  sent_on date not null,
  amount integer not null check (amount > 0),
  from_member uuid not null references public.members(user_id),
  to_member uuid not null references public.members(user_id),
  memo text not null default '' check (char_length(memo) <= 100),
  created_by uuid default auth.uid() references auth.users(id),
  created_at timestamptz not null default now(),
  check (from_member <> to_member)
);
create index if not exists transfers_sent_on_created_at_idx
  on public.transfers (sent_on desc, created_at desc);

create table if not exists public.work_days (
  work_date date primary key,
  kind text not null check (kind in ('office', 'remote', 'in_progress', 'none')),
  start_at timestamptz,
  end_at timestamptz,
  leaves jsonb not null default '[]'::jsonb check (jsonb_typeof(leaves) = 'array'),
  read_at timestamptz not null default now(),
  device_id uuid references public.devices(id) on delete set null
);

create table if not exists public.purchase_receipts (
  transaction_id uuid primary key references public.transactions(id) on delete cascade,
  device_id uuid references public.devices(id) on delete set null,
  source text not null,
  store_label text not null check (btrim(store_label) <> '' and char_length(store_label) between 1 and 100),
  purchased_at timestamptz not null check (isfinite(purchased_at)),
  items_total integer not null check (items_total >= 0),
  discount_total integer not null check (discount_total >= 0),
  delivery_fee integer not null check (delivery_fee >= 0),
  adjust_total integer not null,
  paid_amount integer not null check (paid_amount > 0),
  receipt_key text not null unique check (receipt_key ~ '^[0-9a-f]{64}$'),
  dismissed_at timestamptz,
  created_at timestamptz not null default now(),
  check (items_total::bigint - discount_total + delivery_fee + adjust_total = paid_amount)
);
alter table public.purchase_receipts add column if not exists
  photo_count integer not null default 0 check (photo_count between 0 and 200);
alter table public.purchase_receipts drop constraint if exists purchase_receipts_source_check;
alter table public.purchase_receipts add constraint purchase_receipts_source_check
  check (source in ('lottemart', 'emart', 'coupang', 'naverpay', '11st', 'gmarket', 'auction', 'baemin', 'coupangeats'));

create table if not exists public.purchase_items (
  transaction_id uuid not null references public.purchase_receipts(transaction_id) on delete cascade,
  line_no integer not null check (line_no between 1 and 200),
  kind text not null check (kind in ('item', 'discount', 'delivery', 'adjust')),
  name text not null check (btrim(name) <> '' and char_length(name) between 1 and 200),
  unit_price integer,
  quantity integer check (quantity between 1 and 9999),
  amount integer not null,
  applies_to integer check (applies_to between 1 and 200),
  primary key (transaction_id, line_no),
  foreign key (transaction_id, applies_to) references public.purchase_items(transaction_id, line_no),
  check (kind = 'item' or (unit_price is null and quantity is null)),
  check (kind = 'discount' or applies_to is null),
  check ((kind in ('item', 'delivery') and amount >= 0)
    or (kind = 'discount' and amount <= 0) or kind = 'adjust')
);

create table if not exists public.purchase_photos (
  transaction_id uuid not null,
  line_no integer not null,
  -- JPEG의 첫 세 바이트 FF D8 FF는 base64의 첫 네 글자 /9j/입니다.
  image text not null check (case
    when octet_length(image) between 136 and 53336 and octet_length(image) % 4 = 0
      and image ~ '^/9j/[A-Za-z0-9+/]+={0,2}$'
    then octet_length(decode(image, 'base64')) between 100 and 40000
    else false end),
  created_at timestamptz not null default now(),
  primary key (transaction_id, line_no),
  foreign key (transaction_id, line_no) references public.purchase_items(transaction_id, line_no) on delete cascade
);

create or replace function public.is_member()
returns boolean
language sql stable security definer
set search_path = ''
as $$
  select exists (select 1 from public.members where user_id = (select auth.uid()));
$$;

create or replace function public.touch_transaction_updated_at()
returns trigger
language plpgsql
set search_path = ''
as $$
begin
  new.updated_at := clock_timestamp();
  return new;
end;
$$;
drop trigger if exists transactions_updated_at on public.transactions;
create trigger transactions_updated_at before update on public.transactions
  for each row execute function public.touch_transaction_updated_at();

alter table public.members enable row level security;
alter table public.settings enable row level security;
alter table public.transactions enable row level security;
alter table public.devices enable row level security;
alter table public.purchase_receipts enable row level security;
alter table public.purchase_items enable row level security;
alter table public.purchase_photos enable row level security;
alter table public.transfers enable row level security;
alter table public.work_days enable row level security;

drop policy if exists members_read on public.members;
create policy members_read on public.members for select to authenticated
  using ((select public.is_member()));
drop policy if exists settings_read on public.settings;
create policy settings_read on public.settings for select to authenticated
  using ((select public.is_member()));
drop policy if exists settings_update on public.settings;
create policy settings_update on public.settings for update to authenticated
  using ((select public.is_member())) with check ((select public.is_member()));
drop policy if exists transactions_read on public.transactions;
create policy transactions_read on public.transactions for select to authenticated
  using ((select public.is_member()));
drop policy if exists transactions_insert on public.transactions;
create policy transactions_insert on public.transactions for insert to authenticated
  with check (
    (select public.is_member()) and source = 'manual'
    and device_id is null and external_id is null
    and created_by = (select auth.uid())
  );
drop policy if exists transactions_update on public.transactions;
create policy transactions_update on public.transactions for update to authenticated
  using ((select public.is_member())) with check ((select public.is_member()));
drop policy if exists transactions_delete on public.transactions;
create policy transactions_delete on public.transactions for delete to authenticated
  using ((select public.is_member()));
drop policy if exists transfers_read on public.transfers;
create policy transfers_read on public.transfers for select to authenticated
  using ((select public.is_member()));
drop policy if exists transfers_insert on public.transfers;
create policy transfers_insert on public.transfers for insert to authenticated
  with check ((select public.is_member()) and created_by = (select auth.uid()));
drop policy if exists transfers_delete on public.transfers;
create policy transfers_delete on public.transfers for delete to authenticated
  using ((select public.is_member()));
drop policy if exists devices_read on public.devices;
create policy devices_read on public.devices for select to authenticated
  using ((select public.is_member()));
drop policy if exists devices_revoke on public.devices;
create policy devices_revoke on public.devices for update to authenticated
  using ((select public.is_member())) with check ((select public.is_member()));
drop policy if exists purchase_receipts_read on public.purchase_receipts;
create policy purchase_receipts_read on public.purchase_receipts for select to authenticated
  using ((select public.is_member()));
drop policy if exists purchase_receipts_dismiss on public.purchase_receipts;
create policy purchase_receipts_dismiss on public.purchase_receipts for update to authenticated
  using ((select public.is_member())) with check ((select public.is_member()));
drop policy if exists purchase_items_read on public.purchase_items;
create policy purchase_items_read on public.purchase_items for select to authenticated
  using ((select public.is_member()));
drop policy if exists purchase_photos_read on public.purchase_photos;
create policy purchase_photos_read on public.purchase_photos for select to authenticated
  using ((select public.is_member()));

-- Supabase의 기본 표 권한도 회수하고 필요한 열만 허용합니다.
revoke all on public.members, public.settings, public.transactions, public.devices,
  public.purchase_receipts, public.purchase_items, public.purchase_photos, public.transfers, public.work_days
  from public, anon, authenticated;
revoke all (user_id, display_name, created_at) on public.members from public, anon, authenticated;
revoke all (id, total_budget, grocery_budget, month_start_day) on public.settings from public, anon, authenticated;
revoke all (id, paid_on, paid_at, amount, merchant, category, payer_id, source, device_id,
  external_id, created_by, created_at, updated_at) on public.transactions from public, anon, authenticated;
revoke all (id, member_id, label, token_hash, created_at, last_used_at, revoked_at, kind, status, status_at)
  on public.devices from public, anon, authenticated;
revoke all (transaction_id, device_id, source, store_label, purchased_at, items_total,
  discount_total, delivery_fee, adjust_total, paid_amount, receipt_key, dismissed_at, created_at, photo_count)
  on public.purchase_receipts from public, anon, authenticated;
revoke all (transaction_id, line_no, kind, name, unit_price, quantity, amount, applies_to)
  on public.purchase_items from public, anon, authenticated;
revoke all (transaction_id, line_no, image, created_at)
  on public.purchase_photos from public, anon, authenticated;
revoke all (id, sent_on, amount, from_member, to_member, memo, created_by, created_at)
  on public.transfers from public, anon, authenticated;
-- 근무 기록은 기기 RPC 전용이며, 로그인한 명단 사용자에게도 공개하지 않습니다.
revoke all (work_date, kind, start_at, end_at, leaves, read_at, device_id)
  on public.work_days from public, anon, authenticated;
grant usage on schema public to anon, authenticated;
grant select on public.members, public.settings, public.transactions to authenticated;
grant select on public.purchase_receipts, public.purchase_items, public.purchase_photos to authenticated;
grant update (dismissed_at) on public.purchase_receipts to authenticated;
grant update (total_budget, grocery_budget, month_start_day) on public.settings to authenticated;
-- 자동 입력 식별자는 RPC만 기록합니다. 사용자는 자동 거래의 금액/분류 등만 정정할 수 있습니다.
grant insert (paid_on, amount, merchant, category, payer_id) on public.transactions to authenticated;
grant update (paid_on, amount, merchant, category, payer_id) on public.transactions to authenticated;
grant delete on public.transactions to authenticated;
grant select, delete on public.transfers to authenticated;
grant insert (sent_on, amount, from_member, to_member, memo) on public.transfers to authenticated;
grant select (id, member_id, label, created_at, last_used_at, revoked_at, kind, status, status_at)
  on public.devices to authenticated;
grant update (revoked_at) on public.devices to authenticated;

-- 기본 인자를 가진 새 함수와 옛 1인자 함수가 동시에 남으면 RPC가 모호해집니다.
drop function if exists public.create_device(text);
create or replace function public.create_device(p_label text, p_kind text default 'card')
returns text
language plpgsql security definer
set search_path = ''
as $$
declare
  v_token text;
begin
  if not public.is_member() then
    raise exception '공동생활비 명단에 등록된 사용자만 기기를 연결할 수 있습니다.' using errcode = '42501';
  end if;
  if p_label is null or char_length(btrim(p_label)) not between 1 and 100 then
    raise exception '기기 이름은 1자부터 100자까지 입력해 주세요.' using errcode = '22023';
  end if;
  if p_kind is null or p_kind not in ('card', 'collector') then
    raise exception '올바른 기기 종류를 선택해 주세요.' using errcode = '22023';
  end if;
  v_token := translate(rtrim(encode(extensions.gen_random_bytes(32), 'base64'), '='), '+/', '-_');
  insert into public.devices (member_id, label, token_hash, kind)
    values (auth.uid(), btrim(p_label), encode(extensions.digest(v_token, 'sha256'), 'hex'), p_kind);
  return v_token;
end;
$$;

create or replace function public.ingest_card_payment(
  p_token text,
  p_amount integer,
  p_merchant text,
  p_paid_at timestamptz,
  p_category text,
  p_external_id text,
  p_cancel boolean default false
)
returns json
language plpgsql security definer
set search_path = ''
as $$
declare
  v_device public.devices%rowtype;
  v_id uuid;
begin
  -- 취소/중복 처리와 기기 해제 사이의 경쟁을 막습니다.
  select * into v_device from public.devices
    where token_hash = encode(extensions.digest(p_token, 'sha256'), 'hex')
      and revoked_at is null and kind = 'card'
    for update;
  if not found then
    raise exception 'invalid device code' using errcode = '28000';
  end if;
  if p_amount is null or p_amount <= 0 then
    raise exception '결제 금액은 0보다 큰 정수여야 합니다.' using errcode = '22023';
  end if;
  if p_category is null or p_category not in ('grocery', 'other') then
    raise exception '올바른 지출 분류를 선택해 주세요.' using errcode = '22023';
  end if;
  if p_paid_at is null or not isfinite(p_paid_at) then
    raise exception '결제 일시를 입력해 주세요.' using errcode = '22023';
  end if;
  if p_external_id is null or btrim(p_external_id) = '' then
    raise exception '결제 내역의 고유 번호가 필요합니다.' using errcode = '22023';
  end if;
  if p_cancel is null then
    raise exception '취소 여부를 입력해 주세요.' using errcode = '22023';
  end if;

  insert into public.transactions (paid_on, paid_at, amount, merchant, category, payer_id, source, device_id, external_id)
    values (
      (p_paid_at at time zone 'Asia/Seoul')::date,
      p_paid_at,
      case when p_cancel then -p_amount else p_amount end,
      left(coalesce(p_merchant, ''), 100), p_category, v_device.member_id,
      'auto', v_device.id, p_external_id
    )
    on conflict (device_id, external_id) do nothing
    returning id into v_id;
  update public.devices set last_used_at = clock_timestamp() where id = v_device.id;
  if v_id is null then
    return json_build_object('status', 'duplicate');
  end if;
  return json_build_object('status', 'added', 'id', v_id);
end;
$$;

create or replace function public.withdraw_card_payment(p_token text, p_external_id text)
returns json
language plpgsql security definer
set search_path = public
as $$
declare
  v_device_id uuid;
  v_removed integer;
begin
  select id into v_device_id from public.devices
    where token_hash = encode(extensions.digest(p_token, 'sha256'), 'hex')
      and revoked_at is null and kind = 'card'
    for update;
  if not found then
    raise exception 'invalid device code' using errcode = '28000';
  end if;
  -- ON DELETE CASCADE로 영수증과 품목, 상품 사진도 함께 지웁니다.
  delete from public.transactions
    where device_id = v_device_id and source = 'auto' and external_id = p_external_id;
  get diagnostics v_removed = row_count;
  update public.devices set last_used_at = clock_timestamp() where id = v_device_id;
  return json_build_object('status', case when v_removed > 0 then 'removed' else 'missing' end);
end;
$$;

create or replace function public.card_report_status(p_token text, p_status jsonb)
returns json
language plpgsql security definer
set search_path = public
as $$
declare
  v_device_id uuid;
  v_status jsonb := '{}'::jsonb;
  v_pending numeric;
begin
  select id into v_device_id from public.devices
    where token_hash = encode(extensions.digest(p_token, 'sha256'), 'hex')
      and revoked_at is null and kind = 'card'
    for update;
  if not found then
    raise exception 'invalid device code' using errcode = '28000';
  end if;
  -- 개인 결제 정보나 알 수 없는 키는 보관하지 않습니다. 잘못된 값도 버립니다.
  if jsonb_typeof(p_status) = 'object' then
    if jsonb_typeof(p_status -> 'app_version') = 'string'
        and char_length(p_status ->> 'app_version') <= 40 then
      v_status := jsonb_build_object('app_version', p_status ->> 'app_version');
    end if;
    if jsonb_typeof(p_status -> 'pending_review') = 'number' then
      v_pending := (p_status ->> 'pending_review')::numeric;
      if v_pending between 0 and 999 and v_pending = trunc(v_pending) then
        v_status := v_status || jsonb_build_object('pending_review', v_pending::integer);
      end if;
    end if;
  end if;
  update public.devices set status = v_status, status_at = now(), last_used_at = clock_timestamp()
    where id = v_device_id;
  return json_build_object('status', 'ok');
end;
$$;

create or replace function public.card_work_days(p_token text, p_from date)
returns json
language plpgsql security definer
set search_path = public
as $$
declare
  v_device_id uuid;
  v_today date := (now() at time zone 'Asia/Seoul')::date;
  v_days json;
begin
  select id into v_device_id from public.devices
    where token_hash = encode(extensions.digest(p_token, 'sha256'), 'hex')
      and revoked_at is null and kind = 'card'
    for update;
  if not found then
    raise exception 'invalid device code' using errcode = '28000';
  end if;
  select coalesce(json_agg(d order by d.work_date), '[]'::json) into v_days
    from (
      select work_date, kind, start_at, end_at, leaves, read_at
      from public.work_days
      where work_date between greatest(p_from, v_today - 45) and v_today
    ) d;
  update public.devices set last_used_at = clock_timestamp() where id = v_device_id;
  return v_days;
end;
$$;

create or replace function public.collector_put_work_days(p_token text, p_days jsonb)
returns json
language plpgsql security definer
set search_path = public
as $$
declare
  v_device_id uuid;
  v_today date := (now() at time zone 'Asia/Seoul')::date;
  v_day jsonb;
  v_work_date date;
  v_kind text;
  v_start timestamptz;
  v_end timestamptz;
  v_leave jsonb;
  v_leave_start timestamptz;
  v_leave_end timestamptz;
  v_field text;
  -- 오프셋이 없는 시각은 DB 세션 시간대에 따라 달라지므로 허용하지 않습니다.
  v_iso_pattern constant text := '^[0-9]{4}-[0-9]{2}-[0-9]{2}T([01][0-9]|2[0-3]):[0-5][0-9](:[0-5][0-9]([.][0-9]+)?)?(Z|[+-][0-9]{2}:[0-5][0-9])$';
  v_saved integer := 0;
  v_skipped integer := 0;
begin
  select id into v_device_id from public.devices
    where token_hash = encode(extensions.digest(p_token, 'sha256'), 'hex')
      and revoked_at is null and kind = 'collector'
    for update;
  if not found then
    raise exception 'invalid device code' using errcode = '28000';
  end if;
  if jsonb_typeof(p_days) is distinct from 'array' then
    raise exception 'invalid work days' using errcode = '22023';
  end if;
  if jsonb_array_length(p_days) > 40 then
    raise exception 'invalid work days' using errcode = '22023';
  end if;
  for v_day in select value from jsonb_array_elements(p_days) loop
    -- 한 줄의 형 변환 실패가 다른 날짜의 저장을 취소하지 않도록 분리합니다.
    begin
      if jsonb_typeof(v_day) is distinct from 'object'
          or jsonb_typeof(v_day -> 'work_date') is distinct from 'string'
          or (v_day ->> 'work_date') !~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
          or jsonb_typeof(v_day -> 'kind') is distinct from 'string' then
        raise exception 'invalid work day' using errcode = '22023';
      end if;
      v_work_date := (v_day ->> 'work_date')::date;
      v_kind := v_day ->> 'kind';
      if v_work_date not between v_today - 45 and v_today
          or v_kind not in ('office', 'remote', 'in_progress', 'none') then
        raise exception 'invalid work day' using errcode = '22023';
      end if;
      foreach v_field in array array['start_at', 'end_at'] loop
        if v_day -> v_field is not null and v_day -> v_field <> 'null'::jsonb then
          if jsonb_typeof(v_day -> v_field) is distinct from 'string'
              or (v_day ->> v_field) !~ v_iso_pattern then
            raise exception 'invalid work day' using errcode = '22023';
          end if;
        end if;
      end loop;
      v_start := (v_day ->> 'start_at')::timestamptz;
      v_end := (v_day ->> 'end_at')::timestamptz;
      if (v_kind in ('office', 'remote') and (v_start is null or v_end is null or v_end <= v_start))
          or (v_kind = 'in_progress' and (v_start is null or v_end is not null))
          or (v_kind = 'none' and (v_start is not null or v_end is not null)) then
        raise exception 'invalid work day' using errcode = '22023';
      end if;
      if v_start is not null and (not isfinite(v_start)
          or (v_start at time zone 'Asia/Seoul')::date <> v_work_date) then
        raise exception 'invalid work day' using errcode = '22023';
      end if;
      if v_end is not null and (not isfinite(v_end) or not (
          (v_end at time zone 'Asia/Seoul')::date = v_work_date
          or ((v_end at time zone 'Asia/Seoul')::date = v_work_date + 1
            and (v_end at time zone 'Asia/Seoul')::time < time '06:00')
        )) then
        raise exception 'invalid work day' using errcode = '22023';
      end if;
      if jsonb_typeof(v_day -> 'leaves') is distinct from 'array' then
        raise exception 'invalid work day' using errcode = '22023';
      end if;
      if jsonb_array_length(v_day -> 'leaves') > 5 then
        raise exception 'invalid work day' using errcode = '22023';
      end if;
      for v_leave in select value from jsonb_array_elements(v_day -> 'leaves') loop
        if v_leave = '{"all_day":true}'::jsonb then
          continue;
        end if;
        if jsonb_typeof(v_leave) is distinct from 'object' then
          raise exception 'invalid work day' using errcode = '22023';
        end if;
        if (v_leave - 'start' - 'end') <> '{}'::jsonb then
          raise exception 'invalid work day' using errcode = '22023';
        end if;
        foreach v_field in array array['start', 'end'] loop
          if jsonb_typeof(v_leave -> v_field) is distinct from 'string'
              or (v_leave ->> v_field) !~ v_iso_pattern then
            raise exception 'invalid work day' using errcode = '22023';
          end if;
        end loop;
        v_leave_start := (v_leave ->> 'start')::timestamptz;
        v_leave_end := (v_leave ->> 'end')::timestamptz;
        if not isfinite(v_leave_start) or not isfinite(v_leave_end) or v_leave_end <= v_leave_start then
          raise exception 'invalid work day' using errcode = '22023';
        end if;
      end loop;
      insert into public.work_days (work_date, kind, start_at, end_at, leaves, read_at, device_id)
        values (v_work_date, v_kind, v_start, v_end, v_day -> 'leaves', now(), v_device_id)
        on conflict (work_date) do update set kind = excluded.kind, start_at = excluded.start_at,
          end_at = excluded.end_at,
          -- 지난날의 빈 배열은 휴가 취소가 아니라 수집 화면에서 재확인할 수 없음을 뜻합니다.
          leaves = case when excluded.work_date < v_today and excluded.leaves = '[]'::jsonb
            then work_days.leaves else excluded.leaves end,
          read_at = excluded.read_at, device_id = excluded.device_id;
      v_saved := v_saved + 1;
    exception when data_exception or check_violation or not_null_violation then
      v_skipped := v_skipped + 1;
    end;
  end loop;
  update public.devices set last_used_at = clock_timestamp() where id = v_device_id;
  return json_build_object('status', 'ok', 'saved', v_saved, 'skipped', v_skipped);
end;
$$;

create or replace function public.collector_pending_payments(p_token text)
returns json
language plpgsql security definer
set search_path = ''
as $$
declare
  v_device_id uuid;
  v_payments json;
begin
  select id into v_device_id from public.devices
    where token_hash = encode(extensions.digest(p_token, 'sha256'), 'hex')
      and revoked_at is null and kind = 'collector'
    for update;
  if not found then
    raise exception 'invalid device code' using errcode = '28000';
  end if;
  select coalesce(json_agg(p order by p.paid_at desc, p.id), '[]'::json) into v_payments
    from (
      select t.id, t.amount, t.merchant, t.paid_at
      from public.transactions t
      where t.source = 'auto' and t.amount > 0
        and t.paid_at between now() - interval '35 days' and now()
        and not exists (select 1 from public.purchase_receipts r where r.transaction_id = t.id)
      order by t.paid_at desc, t.id
      limit 200
    ) p;
  update public.devices set last_used_at = clock_timestamp() where id = v_device_id;
  return v_payments;
end;
$$;

create or replace function public.collector_submit_purchase(
  p_token text, p_transaction_id uuid, p_receipt jsonb
)
returns json
language plpgsql security definer
set search_path = ''
as $$
declare
  v_device_id uuid;
  v_payment public.transactions%rowtype;
  v_receipt public.purchase_receipts%rowtype;
  v_field text;
  v_line jsonb;
  v_totals record;
  v_inserted uuid;
begin
  select id into v_device_id from public.devices
    where token_hash = encode(extensions.digest(p_token, 'sha256'), 'hex')
      and revoked_at is null and kind = 'collector'
    for update;
  if not found then
    raise exception 'invalid device code' using errcode = '28000';
  end if;
  update public.devices set last_used_at = clock_timestamp() where id = v_device_id;

  -- 검사 중 금액 변경·삭제와 다른 수집기의 동시 등록을 막습니다.
  select * into v_payment from public.transactions where id = p_transaction_id for update;
  if not found then
    return json_build_object('status', 'not_found');
  end if;
  -- 지운 품목도 다시 수집하지 않으며, 재전송은 중복으로 처리합니다.
  if exists (select 1 from public.purchase_receipts where transaction_id = p_transaction_id) then
    return json_build_object('status', 'duplicate');
  end if;
  if v_payment.source <> 'auto' or v_payment.amount <= 0 or v_payment.paid_at is null
      or not (v_payment.paid_at between now() - interval '35 days' and now()) then
    return json_build_object('status', 'not_found');
  end if;

  -- 형 변환·제약 오류에는 입력이 포함될 수 있으므로 고정된 결과만 반환합니다.
  -- 이 블록은 함께 롤백되어 잘못된 명세의 일부가 남지 않습니다.
  begin
    if jsonb_typeof(p_receipt) is distinct from 'object' then
      return json_build_object('status', 'mismatch');
    end if;
    foreach v_field in array array['source', 'store_label', 'purchased_at', 'receipt_key'] loop
      if jsonb_typeof(p_receipt -> v_field) is distinct from 'string' then
        return json_build_object('status', 'mismatch');
      end if;
    end loop;
    foreach v_field in array array['items_total', 'discount_total', 'delivery_fee', 'adjust_total', 'paid_amount'] loop
      if jsonb_typeof(p_receipt -> v_field) is distinct from 'number'
          or (p_receipt ->> v_field) !~ '^-?[0-9]+$' then
        return json_build_object('status', 'mismatch');
      end if;
    end loop;
    v_receipt.source := p_receipt ->> 'source';
    v_receipt.store_label := p_receipt ->> 'store_label';
    v_receipt.purchased_at := (p_receipt ->> 'purchased_at')::timestamptz;
    v_receipt.items_total := (p_receipt ->> 'items_total')::integer;
    v_receipt.discount_total := (p_receipt ->> 'discount_total')::integer;
    v_receipt.delivery_fee := (p_receipt ->> 'delivery_fee')::integer;
    v_receipt.adjust_total := (p_receipt ->> 'adjust_total')::integer;
    v_receipt.paid_amount := (p_receipt ->> 'paid_amount')::integer;
    v_receipt.receipt_key := p_receipt ->> 'receipt_key';
    if v_receipt.paid_amount <> v_payment.amount or not isfinite(v_receipt.purchased_at)
        or v_receipt.purchased_at < v_payment.paid_at - interval '60 minutes'
        or v_receipt.purchased_at > v_payment.paid_at + interval '60 minutes' then
      return json_build_object('status', 'mismatch');
    end if;
    if jsonb_typeof(p_receipt -> 'lines') is distinct from 'array' then
      return json_build_object('status', 'mismatch');
    end if;
    if jsonb_array_length(p_receipt -> 'lines') not between 1 and 200 then
      return json_build_object('status', 'mismatch');
    end if;
    for v_line in select value from jsonb_array_elements(p_receipt -> 'lines') loop
      if jsonb_typeof(v_line) is distinct from 'object'
          or jsonb_typeof(v_line -> 'kind') is distinct from 'string'
          or jsonb_typeof(v_line -> 'name') is distinct from 'string' then
        return json_build_object('status', 'mismatch');
      end if;
      foreach v_field in array array['line_no', 'amount'] loop
        if jsonb_typeof(v_line -> v_field) is distinct from 'number'
            or (v_line ->> v_field) !~ '^-?[0-9]+$' then
          return json_build_object('status', 'mismatch');
        end if;
      end loop;
      foreach v_field in array array['unit_price', 'quantity', 'applies_to'] loop
        if v_line -> v_field is not null and v_line -> v_field <> 'null'::jsonb then
          if jsonb_typeof(v_line -> v_field) is distinct from 'number'
              or (v_line ->> v_field) !~ '^-?[0-9]+$' then
            return json_build_object('status', 'mismatch');
          end if;
        end if;
      end loop;
    end loop;

    select coalesce(sum(amount), 0) as paid_amount,
      coalesce(sum(amount) filter (where kind = 'item'), 0) as items_total,
      -coalesce(sum(amount) filter (where kind = 'discount'), 0) as discount_total,
      coalesce(sum(amount) filter (where kind = 'delivery'), 0) as delivery_fee,
      coalesce(sum(amount) filter (where kind = 'adjust'), 0) as adjust_total,
      coalesce(array_agg(line_no) filter (where kind = 'item'), array[]::integer[]) as item_numbers,
      coalesce(array_agg(applies_to) filter (where applies_to is not null), array[]::integer[]) as targets
    into v_totals
    from jsonb_to_recordset(p_receipt -> 'lines')
      as l(line_no integer, kind text, amount integer, applies_to integer);
    if v_totals.paid_amount <> v_receipt.paid_amount
        or v_totals.items_total <> v_receipt.items_total
        or v_totals.discount_total <> v_receipt.discount_total
        or v_totals.delivery_fee <> v_receipt.delivery_fee
        or v_totals.adjust_total <> v_receipt.adjust_total
        or not (v_totals.targets <@ v_totals.item_numbers) then
      return json_build_object('status', 'mismatch');
    end if;

    insert into public.purchase_receipts (transaction_id, device_id, source, store_label, purchased_at,
      items_total, discount_total, delivery_fee, adjust_total, paid_amount, receipt_key)
    values (p_transaction_id, v_device_id, v_receipt.source, v_receipt.store_label, v_receipt.purchased_at,
      v_receipt.items_total, v_receipt.discount_total, v_receipt.delivery_fee, v_receipt.adjust_total,
      v_receipt.paid_amount, v_receipt.receipt_key)
    on conflict do nothing returning transaction_id into v_inserted;
    if v_inserted is null then
      return json_build_object('status', 'duplicate');
    end if;
    insert into public.purchase_items (transaction_id, line_no, kind, name, unit_price, quantity, amount, applies_to)
    select p_transaction_id, l.line_no, l.kind, l.name, l.unit_price, l.quantity, l.amount, l.applies_to
      from jsonb_to_recordset(p_receipt -> 'lines')
        as l(line_no integer, kind text, name text, unit_price integer, quantity integer, amount integer, applies_to integer);
    return json_build_object('status', 'added');
  exception
    when data_exception or check_violation or not_null_violation or foreign_key_violation or unique_violation then
      return json_build_object('status', 'mismatch');
  end;
end;
$$;

create or replace function public.collector_put_photos(
  p_token text, p_transaction_id uuid, p_photos jsonb
)
returns json
language plpgsql security definer
set search_path = ''
as $$
declare
  v_device_id uuid;
  v_photo jsonb;
  v_line_no integer;
  v_saved_lines integer[] := array[]::integer[];
begin
  select id into v_device_id from public.devices
    where token_hash = encode(extensions.digest(p_token, 'sha256'), 'hex')
      and revoked_at is null and kind = 'collector'
    for update;
  if not found then
    raise exception 'invalid device code' using errcode = '28000';
  end if;
  update public.devices set last_used_at = clock_timestamp() where id = v_device_id;

  -- 영수증을 보낸 기기만 사진을 붙입니다. 저장 도중 품목 지우기와 겹치지 않게 합니다.
  perform 1 from public.purchase_receipts
    where transaction_id = p_transaction_id and device_id = v_device_id and dismissed_at is null
    for update;
  if not found then
    return json_build_object('status', 'not_found');
  end if;
  if jsonb_typeof(p_photos) is distinct from 'array' then
    return json_build_object('status', 'invalid');
  end if;
  if jsonb_array_length(p_photos) not between 1 and 50 then
    return json_build_object('status', 'invalid');
  end if;

  for v_photo in select value from jsonb_array_elements(p_photos) loop
    if jsonb_typeof(v_photo -> 'line_no') is distinct from 'number'
        or (v_photo ->> 'line_no') !~ '^[1-9][0-9]{0,2}$'
        or jsonb_typeof(v_photo -> 'image') is distinct from 'string' then
      continue;
    end if;
    v_line_no := (v_photo ->> 'line_no')::integer;
    if v_line_no = any(v_saved_lines) or not exists (
      select 1 from public.purchase_items
      where transaction_id = p_transaction_id and line_no = v_line_no and kind = 'item'
    ) then
      continue;
    end if;
    -- 한 줄에서 처음 저장한 사진을 유지하고, 잘못된 사진의 원문은 돌려주지 않습니다.
    begin
      insert into public.purchase_photos (transaction_id, line_no, image)
        values (p_transaction_id, v_line_no, v_photo ->> 'image')
        on conflict (transaction_id, line_no) do update set image = excluded.image;
      v_saved_lines := array_append(v_saved_lines, v_line_no);
    exception when data_exception or check_violation then
      continue;
    end;
  end loop;

  -- 큰 사진은 실시간 발행에서 빼고 영수증 구독으로 개수를 알립니다.
  update public.purchase_receipts set photo_count = (
    select count(*) from public.purchase_photos where transaction_id = p_transaction_id
  ) where transaction_id = p_transaction_id;
  return json_build_object('status', 'ok', 'saved', cardinality(v_saved_lines),
    'skipped', jsonb_array_length(p_photos) - cardinality(v_saved_lines));
end;
$$;

create or replace function public.collector_report_status(p_token text, p_status jsonb)
returns json
language plpgsql security definer
set search_path = ''
as $$
declare
  v_device_id uuid;
  v_store jsonb;
begin
  select id into v_device_id from public.devices
    where token_hash = encode(extensions.digest(p_token, 'sha256'), 'hex')
      and revoked_at is null and kind = 'collector'
    for update;
  if not found then
    raise exception 'invalid device code' using errcode = '28000';
  end if;
  if jsonb_typeof(p_status) is distinct from 'object' or octet_length(p_status::text) > 4096 then
    raise exception 'invalid collector status' using errcode = '22023';
  end if;
  if p_status ? 'stores' then
    if jsonb_typeof(p_status -> 'stores') is distinct from 'object' then
      raise exception 'invalid collector status' using errcode = '22023';
    end if;
    for v_store in select value from jsonb_each(p_status -> 'stores') loop
      if jsonb_typeof(v_store) is distinct from 'object'
          or jsonb_typeof(v_store -> 'state') is distinct from 'string'
          or v_store ->> 'state' not in ('ok', 'login_required', 'blocked', 'layout_changed', 'not_ready', 'disabled') then
        raise exception 'invalid collector status' using errcode = '22023';
      end if;
    end loop;
  end if;
  update public.devices set status = p_status, status_at = clock_timestamp(), last_used_at = clock_timestamp()
    where id = v_device_id;
  return json_build_object('status', 'ok');
end;
$$;

create or replace function public.add_member(p_email text, p_name text)
returns void
language plpgsql security definer
set search_path = ''
as $$
declare
  v_user_id uuid;
begin
  select id into v_user_id from auth.users where lower(email) = lower(btrim(p_email));
  if not found then
    raise exception '해당 이메일의 사용자를 찾을 수 없습니다. 먼저 Auth 계정을 만들어 주세요.' using errcode = '22023';
  end if;
  if p_name is null or char_length(btrim(p_name)) not between 1 and 100 then
    raise exception '이름은 1자부터 100자까지 입력해 주세요.' using errcode = '22023';
  end if;
  insert into public.members (user_id, display_name) values (v_user_id, btrim(p_name))
    on conflict (user_id) do update set display_name = excluded.display_name;
end;
$$;

-- 함수의 기본 PUBLIC 실행 권한을 제거합니다. add_member는 SQL 편집기에서만 실행합니다.
revoke all on function public.is_member() from public, anon, authenticated;
revoke all on function public.touch_transaction_updated_at() from public, anon, authenticated;
revoke all on function public.create_device(text, text) from public, anon, authenticated;
revoke all on function public.ingest_card_payment(text, integer, text, timestamptz, text, text, boolean)
  from public, anon, authenticated;
revoke all on function public.add_member(text, text) from public, anon, authenticated;
revoke all on function public.collector_pending_payments(text),
  public.collector_submit_purchase(text, uuid, jsonb), public.collector_put_photos(text, uuid, jsonb),
  public.collector_report_status(text, jsonb)
  from public, anon, authenticated;
revoke all on function public.withdraw_card_payment(text, text), public.card_report_status(text, jsonb),
  public.card_work_days(text, date), public.collector_put_work_days(text, jsonb)
  from public, anon, authenticated;
-- Supabase의 기본 설정으로 service_role에 자동 부여된 사진 표와 함수 권한도 제거합니다.
do $$
begin
  if exists (select 1 from pg_catalog.pg_roles where rolname = 'service_role') then
    execute 'revoke all on public.purchase_photos from service_role';
    execute 'revoke all (transaction_id, line_no, image, created_at) on public.purchase_photos from service_role';
    execute 'revoke all on function public.is_member(), public.touch_transaction_updated_at(),
      public.create_device(text, text), public.add_member(text, text),
      public.collector_pending_payments(text), public.collector_submit_purchase(text, uuid, jsonb),
      public.collector_put_photos(text, uuid, jsonb), public.collector_report_status(text, jsonb),
      public.withdraw_card_payment(text, text), public.card_report_status(text, jsonb),
      public.card_work_days(text, date), public.collector_put_work_days(text, jsonb),
      public.ingest_card_payment(text, integer, text, timestamptz, text, text, boolean) from service_role';
  end if;
end;
$$;
grant execute on function public.is_member() to authenticated;
grant execute on function public.create_device(text, text) to authenticated;
grant execute on function public.ingest_card_payment(text, integer, text, timestamptz, text, text, boolean)
  to anon, authenticated;
grant execute on function public.collector_pending_payments(text),
  public.collector_submit_purchase(text, uuid, jsonb), public.collector_put_photos(text, uuid, jsonb),
  public.collector_report_status(text, jsonb)
  to anon, authenticated;
grant execute on function public.withdraw_card_payment(text, text), public.card_report_status(text, jsonb),
  public.card_work_days(text, date), public.collector_put_work_days(text, jsonb)
  to anon, authenticated;

do $$
begin
  if not exists (
    select 1 from pg_catalog.pg_publication_tables
    where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'transactions'
  ) then
    alter publication supabase_realtime add table public.transactions;
  end if;
  if not exists (
    select 1 from pg_catalog.pg_publication_tables
    where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'transfers'
  ) then
    alter publication supabase_realtime add table public.transfers;
  end if;
  if not exists (
    select 1 from pg_catalog.pg_publication_tables
    where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'purchase_receipts'
  ) then
    alter publication supabase_realtime add table public.purchase_receipts;
  end if;
end;
$$;

commit;
