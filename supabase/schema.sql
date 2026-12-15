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
create index if not exists transactions_paid_on_created_at_idx
  on public.transactions (paid_on desc, created_at desc);
create index if not exists transactions_payer_id_idx on public.transactions (payer_id);
create index if not exists devices_member_id_idx on public.devices (member_id);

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
drop policy if exists devices_read on public.devices;
create policy devices_read on public.devices for select to authenticated
  using ((select public.is_member()));
drop policy if exists devices_revoke on public.devices;
create policy devices_revoke on public.devices for update to authenticated
  using ((select public.is_member())) with check ((select public.is_member()));

-- Supabase의 기본 표 권한도 회수하고 필요한 열만 허용합니다.
revoke all on public.members, public.settings, public.transactions, public.devices
  from public, anon, authenticated;
revoke all (user_id, display_name, created_at) on public.members from public, anon, authenticated;
revoke all (id, total_budget, grocery_budget, month_start_day) on public.settings from public, anon, authenticated;
revoke all (id, paid_on, amount, merchant, category, payer_id, source, device_id,
  external_id, created_by, created_at, updated_at) on public.transactions from public, anon, authenticated;
revoke all (id, member_id, label, token_hash, created_at, last_used_at, revoked_at)
  on public.devices from public, anon, authenticated;
grant usage on schema public to anon, authenticated;
grant select on public.members, public.settings, public.transactions to authenticated;
grant update (total_budget, grocery_budget, month_start_day) on public.settings to authenticated;
-- 자동 입력 식별자는 RPC만 기록합니다. 사용자는 자동 거래의 금액/분류 등만 정정할 수 있습니다.
grant insert (paid_on, amount, merchant, category, payer_id) on public.transactions to authenticated;
grant update (paid_on, amount, merchant, category, payer_id) on public.transactions to authenticated;
grant delete on public.transactions to authenticated;
grant select (id, member_id, label, created_at, last_used_at, revoked_at) on public.devices to authenticated;
grant update (revoked_at) on public.devices to authenticated;

create or replace function public.create_device(p_label text)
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
  v_token := translate(rtrim(encode(extensions.gen_random_bytes(32), 'base64'), '='), '+/', '-_');
  insert into public.devices (member_id, label, token_hash)
    values (auth.uid(), btrim(p_label), encode(extensions.digest(v_token, 'sha256'), 'hex'));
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
      and revoked_at is null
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

  insert into public.transactions (paid_on, amount, merchant, category, payer_id, source, device_id, external_id)
    values (
      (p_paid_at at time zone 'Asia/Seoul')::date,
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
revoke all on function public.create_device(text) from public, anon, authenticated;
revoke all on function public.ingest_card_payment(text, integer, text, timestamptz, text, text, boolean)
  from public, anon, authenticated;
revoke all on function public.add_member(text, text) from public, anon, authenticated;
-- Supabase의 기본 권한 설정으로 service_role에 자동 부여된 함수 실행 권한도 제거합니다.
do $$
begin
  if exists (select 1 from pg_catalog.pg_roles where rolname = 'service_role') then
    execute 'revoke all on function public.is_member(), public.touch_transaction_updated_at(),
      public.create_device(text), public.add_member(text, text),
      public.ingest_card_payment(text, integer, text, timestamptz, text, text, boolean) from service_role';
  end if;
end;
$$;
grant execute on function public.is_member() to authenticated;
grant execute on function public.create_device(text) to authenticated;
grant execute on function public.ingest_card_payment(text, integer, text, timestamptz, text, text, boolean)
  to anon, authenticated;

do $$
begin
  if not exists (
    select 1 from pg_catalog.pg_publication_tables
    where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'transactions'
  ) then
    alter publication supabase_realtime add table public.transactions;
  end if;
end;
$$;

commit;
